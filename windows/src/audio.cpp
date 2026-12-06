#include "audio.hpp"
#include <audioclient.h>
#include <avrt.h>
#include <deque>
#include <mmdeviceapi.h>
#include <wrl/implements.h>
namespace tk {
namespace {
class DeviceEvents final
    : public Microsoft::WRL::RuntimeClass<Microsoft::WRL::RuntimeClassFlags<Microsoft::WRL::ClassicCom>,
                                          IMMNotificationClient> {
  public:
    std::atomic<bool> changed{false};
    std::wstring currentDevice;
    HRESULT STDMETHODCALLTYPE OnDefaultDeviceChanged(EDataFlow f, ERole r, LPCWSTR) override {
        if (f == eRender && r == eMultimedia)
            changed = true;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnDeviceStateChanged(LPCWSTR id, DWORD state) override {
        if (id && currentDevice == id && state != DEVICE_STATE_ACTIVE)
            changed = true;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnDeviceAdded(LPCWSTR) override {
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnDeviceRemoved(LPCWSTR id) override {
        if (id && currentDevice == id)
            changed = true;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnPropertyValueChanged(LPCWSTR, const PROPERTYKEY) override {
        return S_OK;
    }
};
struct Ring {
    std::mutex mutex;
    std::condition_variable_any cv;
    std::vector<float> data;
    size_t read = 0, write = 0, count = 0;
    bool eof = false;
    std::string error;
    struct Status {
        size_t count;
        bool eof;
        std::string error;
    };
    explicit Ring(size_t capacity) : data(capacity) {}
    bool push(std::span<const float> input, std::stop_token stop) {
        size_t offset = 0;
        while (offset < input.size()) {
            std::unique_lock lock(mutex);
            if (!cv.wait(lock, stop, [&] { return count < data.size(); }))
                return false;
            size_t n = std::min({input.size() - offset, data.size() - count, data.size() - write});
            std::copy_n(input.data() + offset, n, data.data() + write);
            write = (write + n) % data.size();
            count += n;
            offset += n;
            lock.unlock();
            cv.notify_all();
        }
        return true;
    }
    size_t pop(std::span<float> output) {
        std::lock_guard lock(mutex);
        size_t n = std::min(output.size(), count);
        size_t first = std::min(n, data.size() - read);
        std::copy_n(data.data() + read, first, output.data());
        std::copy_n(data.data(), n - first, output.data() + first);
        read = (read + n) % data.size();
        count -= n;
        cv.notify_all();
        return n;
    }
    Status status() {
        std::lock_guard lock(mutex);
        return {count, eof, error};
    }
};
// One bounded producer per source. The second producer is created only near a track's end.
// Both always decode to the same device rate and stereo float layout.
class Decoder {
  public:
    Ring ring;

  private:
    std::jthread thread;

  public:
    Decoder(const Track &track, double start, int rate)
        : ring((size_t)rate * 2 * 2), thread([this, track, start, rate](std::stop_token stop) {
              try {
                  std::wostringstream offset;
                  offset.imbue(std::locale::classic());
                  offset << std::fixed << std::setprecision(6) << start;
                  Process child(tool(L"ffmpeg.exe"),
                                {L"-nostdin",
                                 L"-hide_banner",
                                 L"-v",
                                 L"error",
                                 L"-ss",
                                 offset.str(),
                                 L"-protocol_whitelist",
                                 L"file,pipe",
                                 L"-i",
                                 wide(track.path),
                                 L"-map",
                                 L"0:a:0",
                                 L"-vn",
                                 L"-af",
                                 L"aresample=resampler=soxr:precision=28",
                                 L"-ar",
                                 std::to_wstring(rate),
                                 L"-ac",
                                 L"2",
                                 L"-c:a",
                                 L"pcm_f32le",
                                 L"-f",
                                 L"f32le",
                                 L"pipe:1"},
                                {}, false);
                  std::byte bytes[32768];
                  std::vector<std::byte> pending;
                  auto last = std::chrono::steady_clock::now();
                  while (!stop.stop_requested()) {
                      size_t n = child.read(bytes);
                      if (n) {
                          last = std::chrono::steady_clock::now();
                          pending.insert(pending.end(), bytes, bytes + n);
                          size_t samples = pending.size() / 8 * 2;
                          std::vector<float> values(samples);
                          memcpy(values.data(), pending.data(), samples * 4);
                          for (auto &x : values)
                              if (!std::isfinite(x))
                                  x = 0;
                          pending.erase(pending.begin(), pending.begin() + samples * 4);
                          if (!ring.push(values, stop))
                              break;
                      } else if (!child.running()) {
                          if (child.exitCode())
                              throw std::runtime_error("音源をデコードできません。");
                          break;
                      } else {
                          if (std::chrono::steady_clock::now() - last > std::chrono::seconds(20))
                              throw std::runtime_error("音源の読み込みが停止しました。");
                          std::this_thread::sleep_for(std::chrono::milliseconds(4));
                      }
                  }
              } catch (const std::exception &e) {
                  std::lock_guard lock(ring.mutex);
                  ring.error = e.what();
              }
              {
                  std::lock_guard lock(ring.mutex);
                  ring.eof = true;
              }
              ring.cv.notify_all();
          }) {}
    ~Decoder() {
        thread.request_stop();
        ring.cv.notify_all();
        if (thread.joinable())
            thread.join();
    }
};
struct Boundary {
    uint64_t frame, serial;
    double offset;
    Track track;
};
} // namespace
Audio::Audio(std::function<void(bool, uint64_t)> changed)
    : changed_(std::move(changed)), thread_([this](std::stop_token stop) { loop(stop); }) {}
Audio::~Audio() {
    thread_.request_stop();
    wake_.notify_all();
}
void Audio::play(const Track &t, double start, bool paused) {
    std::lock_guard lock(mutex_);
    track_ = t;
    requestedPosition_ = std::isfinite(start) ? std::clamp(start, 0., std::max(0., t.duration - .02)) : 0;
    position_ = requestedPosition_;
    hasTrack_ = true;
    paused_ = paused;
    loading_ = !paused;
    error_.clear();
    ++generation_;
    ++trackSerial_;
    underruns_ = 0;
    wake_.notify_all();
    changed_(false, generation_);
}
void Audio::toggle() {
    std::lock_guard lock(mutex_);
    if (!hasTrack_)
        return;
    paused_ = !paused_;
    loading_ = !paused_;
    wake_.notify_all();
    changed_(false, generation_);
}
void Audio::pause() {
    std::lock_guard lock(mutex_);
    paused_ = true;
    loading_ = false;
    wake_.notify_all();
    changed_(false, generation_);
}
void Audio::stop() {
    std::lock_guard lock(mutex_);
    hasTrack_ = false;
    paused_ = true;
    loading_ = false;
    position_ = 0;
    ++generation_;
    wake_.notify_all();
    changed_(false, generation_);
}
void Audio::seek(double seconds) {
    if (!std::isfinite(seconds))
        return;
    std::lock_guard lock(mutex_);
    if (!hasTrack_)
        return;
    requestedPosition_ = std::clamp(seconds, 0., std::max(0., track_.duration - .02));
    position_ = requestedPosition_;
    loading_ = !paused_;
    ++generation_;
    wake_.notify_all();
    changed_(false, generation_);
}
void Audio::volume(float value) {
    if (std::isfinite(value))
        volume_ = std::clamp(value, 0.f, 1.f);
}
void Audio::setNext(std::optional<Track> track, uint64_t afterSerial) {
    std::lock_guard lock(mutex_);
    if (nextAfterSerial_ == afterSerial &&
        ((!track && !nextTrack_) ||
         (track && nextTrack_ && track->path == nextTrack_->path && track->id == nextTrack_->id)))
        return;
    nextTrack_ = std::move(track);
    nextAfterSerial_ = afterSerial;
    ++nextRevision_;
}
AudioSnapshot Audio::snapshot() const {
    std::lock_guard lock(mutex_);
    return {hasTrack_ ? track_ : Track{},
            position_.load(),
            hasTrack_ && !paused_ && error_.empty(),
            loading_.load(),
            error_,
            generation_,
            trackSerial_,
            underruns_.load()};
}
void Audio::loop(std::stop_token stop) {
    ComApartment apartment;
    while (!stop.stop_requested()) {
        Track initial;
        double start;
        uint64_t generation, serial;
        {
            std::unique_lock lock(mutex_);
            if (!wake_.wait(lock, stop, [&] { return hasTrack_ && !paused_; }))
                break;
            initial = track_;
            start = requestedPosition_;
            generation = generation_;
            serial = trackSerial_;
        }
        auto current = [&] {
            std::lock_guard lock(mutex_);
            return !stop.stop_requested() && hasTrack_ && generation_ == generation;
        };
        try {
            ComPtr<IMMDeviceEnumerator> enumerator;
            check(CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL,
                                   IID_PPV_ARGS(&enumerator)),
                  "Audio devices");
            ComPtr<IMMDevice> device;
            check(enumerator->GetDefaultAudioEndpoint(eRender, eMultimedia, &device), "音声出力デバイス");
            auto events = Microsoft::WRL::Make<DeviceEvents>();
            LPWSTR endpoint = nullptr;
            check(device->GetId(&endpoint), "Audio endpoint");
            events->currentDevice = endpoint;
            CoTaskMemFree(endpoint);
            check(enumerator->RegisterEndpointNotificationCallback(events.Get()), "Audio device changes");
            struct Unregister {
                IMMDeviceEnumerator *enumerator;
                IMMNotificationClient *events;
                ~Unregister() {
                    enumerator->UnregisterEndpointNotificationCallback(events);
                }
            } unregister{enumerator.Get(), events.Get()};
            ComPtr<IAudioClient> client;
            check(device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, &client), "WASAPI");
            WAVEFORMATEX *mix = nullptr;
            check(client->GetMixFormat(&mix), "Audio format");
            int rate = (int)mix->nSamplesPerSec;
            CoTaskMemFree(mix);
            WAVEFORMATEX format{WAVE_FORMAT_IEEE_FLOAT, 2, (DWORD)rate, (DWORD)(rate * 8), 8, 32, 0};
            check(client->Initialize(AUDCLNT_SHAREMODE_SHARED,
                                     AUDCLNT_STREAMFLAGS_EVENTCALLBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM |
                                         AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY,
                                     1000000, 0, &format, nullptr),
                  "WASAPI共有モード");
            Handle audioEvent(CreateEventW(nullptr, FALSE, FALSE, nullptr));
            check(client->SetEventHandle(audioEvent), "Audio event");
            UINT32 bufferFrames{};
            check(client->GetBufferSize(&bufferFrames), "Audio buffer");
            ComPtr<IAudioRenderClient> renderer;
            check(client->GetService(IID_PPV_ARGS(&renderer)), "Audio renderer");
            auto decoder = std::make_unique<Decoder>(initial, start, rate);
            std::unique_ptr<Decoder> prepared;
            std::optional<Track> preparedTrack;
            uint64_t preparedRevision = 0, consumedRevision = 0;
            Track decodingTrack = initial;
            uint64_t decodingSerial = serial, decodingStartFrame = 0;
            double decodingOffset = start;
            uint64_t submitted = 0, audibleStartFrame = 0;
            double audibleOffset = start;
            std::deque<Boundary> boundaries;
            bool started = false, ended = false, starved = false;
            std::vector<float> data((size_t)bufferFrames * 2);
            DWORD taskIndex{};
            HANDLE scheduling = AvSetMmThreadCharacteristicsW(L"Audio", &taskIndex);
            struct Revert {
                HANDLE h;
                ~Revert() {
                    if (h)
                        AvRevertMmThreadCharacteristics(h);
                }
            } revert{scheduling};
            while (current()) {
                bool paused;
                std::optional<Track> hint;
                uint64_t hintRevision = 0;
                {
                    std::lock_guard lock(mutex_);
                    paused = paused_;
                    if (nextAfterSerial_ == decodingSerial && nextRevision_ != consumedRevision) {
                        hint = nextTrack_;
                        hintRevision = nextRevision_;
                    }
                }
                if (paused || events->changed.exchange(false)) {
                    if (started) {
                        check(client->Stop(), "Pause");
                        started = false;
                    }
                    std::lock_guard lock(mutex_);
                    if (generation_ == generation && hasTrack_) {
                        requestedPosition_ = position_;
                        if (!paused)
                            ++generation_;
                    }
                    loading_ = false;
                    break;
                }
                if (prepared && hintRevision != preparedRevision) {
                    prepared.reset();
                    preparedTrack.reset();
                }
                auto status = decoder->ring.status();
                double decodedPosition = decodingOffset + (double)(submitted - decodingStartFrame) / rate;
                if (hint && !prepared && (status.eof || decodingTrack.duration - decodedPosition <= 4.)) {
                    prepared = std::make_unique<Decoder>(*hint, 0, rate);
                    preparedTrack = hint;
                    preparedRevision = hintRevision;
                }
                UINT32 padding{};
                check(client->GetCurrentPadding(&padding), "音声出力");
                uint64_t audible = submitted > padding ? submitted - padding : 0;
                while (!boundaries.empty() && audible >= boundaries.front().frame) {
                    auto boundary = std::move(boundaries.front());
                    boundaries.pop_front();
                    audibleStartFrame = boundary.frame;
                    audibleOffset = boundary.offset;
                    {
                        std::lock_guard lock(mutex_);
                        if (generation_ == generation) {
                            track_ = boundary.track;
                            trackSerial_ = boundary.serial;
                            requestedPosition_ = 0;
                        }
                    }
                    changed_(false, generation);
                }
                {
                    std::lock_guard lock(mutex_);
                    if (generation_ != generation)
                        break;
                    position_ = audibleOffset + (double)(audible - audibleStartFrame) / rate;
                }
                UINT32 available = bufferFrames - padding;
                size_t samples = 0;
                for (int transitions = 0; available && samples < (size_t)available * 2 && transitions < 8;
                     ++transitions) {
                    size_t n = decoder->ring.pop(
                        std::span<float>(data.data() + samples, (size_t)available * 2 - samples));
                    samples += n;
                    status = decoder->ring.status();
                    if (status.count || !status.eof)
                        break;
                    if (!status.error.empty())
                        throw std::runtime_error(status.error);
                    if (!prepared)
                        break;
                    auto ready = prepared->ring.status();
                    if (!ready.count) {
                        if (ready.eof)
                            throw std::runtime_error(
                                ready.error.empty() ? "次の音源に再生できる音声がありません。" : ready.error);
                        break;
                    }
                    uint64_t boundaryFrame = submitted + samples / 2;
                    consumedRevision = preparedRevision;
                    decoder = std::move(prepared);
                    decodingTrack = *preparedTrack;
                    preparedTrack.reset();
                    decodingOffset = 0;
                    decodingStartFrame = boundaryFrame;
                    ++decodingSerial;
                    boundaries.push_back({boundaryFrame, decodingSerial, 0, decodingTrack});
                }
                if (samples) {
                    std::lock_guard packetLock(mutex_);
                    if (generation_ != generation)
                        break;
                    UINT32 frames = (UINT32)(samples / 2);
                    BYTE *output = nullptr;
                    check(renderer->GetBuffer(frames, &output), "Render buffer");
                    float gain = volume_.load();
                    for (size_t i = 0; i < samples; ++i)
                        data[i] *= gain;
                    memcpy(output, data.data(), samples * sizeof(float));
                    check(renderer->ReleaseBuffer(frames, 0), "Render audio");
                    submitted += frames;
                    loading_ = false;
                    starved = false;
                    if (!started) {
                        check(client->Start(), "Play");
                        started = true;
                    }
                } else if (!padding) {
                    auto final = decoder->ring.status();
                    if (final.eof && !final.count && !prepared) {
                        if (!final.error.empty())
                            throw std::runtime_error(final.error);
                        ended = true;
                        break;
                    }
                    if (started && !starved) {
                        ++underruns_;
                        starved = true;
                    }
                    loading_ = true;
                }
                if (started)
                    WaitForSingleObject(audioEvent, 50);
                else
                    std::this_thread::sleep_for(std::chrono::milliseconds(5));
            }
            if (started)
                client->Stop();
            prepared.reset();
            decoder.reset();
            if (ended && current()) {
                bool committed = false;
                {
                    std::lock_guard lock(mutex_);
                    if (generation_ == generation) {
                        paused_ = true;
                        hasTrack_ = false;
                        loading_ = false;
                        committed = true;
                    }
                }
                if (committed)
                    changed_(true, generation);
            }
        } catch (const std::exception &e) {
            if (current()) {
                std::string error = e.what();
                bool invalidated = error.find("88890004") != std::string::npos;
                {
                    std::lock_guard lock(mutex_);
                    if (generation_ == generation) {
                        if (invalidated) {
                            requestedPosition_ = position_;
                            ++generation_;
                        } else {
                            error_ = error;
                            paused_ = true;
                            hasTrack_ = false;
                            loading_ = false;
                        }
                    }
                }
                changed_(false, generation);
            }
        }
    }
}
} // namespace tk
