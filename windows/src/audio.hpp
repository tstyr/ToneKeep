#pragma once
#include "media.hpp"
namespace tk {
struct AudioSnapshot {
    Track track;
    double position = 0;
    bool playing = false, loading = false;
    std::string error;
    uint64_t generation = 0;
    uint64_t trackSerial = 0, underruns = 0;
};
class Audio {
    mutable std::mutex mutex_;
    std::condition_variable_any wake_;
    Track track_;
    double requestedPosition_ = 0;
    uint64_t generation_ = 0;
    uint64_t trackSerial_ = 0, nextRevision_ = 0, nextAfterSerial_ = 0;
    std::optional<Track> nextTrack_;
    std::atomic<uint64_t> underruns_{0};
    bool hasTrack_ = false, paused_ = true;
    std::string error_;
    std::atomic<double> position_{0};
    std::atomic<float> volume_{.75f};
    std::atomic<bool> loading_{false};
    std::function<void(bool, uint64_t)> changed_;
    std::jthread thread_;
    void loop(std::stop_token stop);

  public:
    explicit Audio(std::function<void(bool ended, uint64_t generation)> changed);
    ~Audio();
    void play(const Track &track, double start = 0, bool paused = false);
    void toggle();
    void pause();
    void stop();
    void seek(double seconds);
    void volume(float value);
    void setNext(std::optional<Track> track, uint64_t afterSerial);
    float volume() const {
        return volume_.load();
    }
    AudioSnapshot snapshot() const;
};
} // namespace tk
