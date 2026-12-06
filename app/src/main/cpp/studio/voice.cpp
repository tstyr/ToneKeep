#include "voice.h"
#include "rubberband/RubberBandStretcher.h"

#include <algorithm>
#include <cmath>
#include <fstream>
#include <limits>
#include <stdexcept>
#include <vector>

using RubberBand::RubberBandStretcher;

void tonekeep::renderVoice(const std::string &input, const std::string &output, int rate,
                           int channels, double pitch, double tempo, Formants mode,
                           double formants, const std::function<bool(double)> &active) {
    if (rate < 8000 || rate > 384000 || channels < 1 || channels > 32 ||
        !(pitch >= 0.5 && pitch <= 2.0) || !(tempo >= 0.5 && tempo <= 2.0) ||
        !(formants >= 0.707 && formants <= 1.415)) {
        throw std::invalid_argument("Invalid Studio voice settings");
    }
    std::ifstream source(input, std::ios::binary | std::ios::ate);
    const auto bytes = source.tellg();
    const size_t stride = sizeof(float) * channels;
    if (bytes <= 0 || bytes % stride != 0) throw std::runtime_error("Invalid voice input PCM");
    const auto frameCount = static_cast<unsigned long long>(bytes) / stride;
    if (frameCount > std::numeric_limits<size_t>::max() / 2) {
        throw std::runtime_error("Voice input is too long");
    }
    const size_t frames = static_cast<size_t>(frameCount);
    std::ofstream target(output, std::ios::binary | std::ios::trunc);
    if (!target) throw std::runtime_error("Cannot open output PCM");

    auto options = RubberBandStretcher::OptionEngineFiner |
                   RubberBandStretcher::OptionChannelsTogether |
                   RubberBandStretcher::OptionThreadingNever;
    if (mode != Formants::FollowPitch) options |= RubberBandStretcher::OptionFormantPreserved;
    RubberBandStretcher stretcher(rate, channels, options, 1.0 / tempo, pitch);
    if (stretcher.getEngineVersion() != 3) throw std::runtime_error("Rubber Band R3 unavailable");
    // R3 applies the envelope scale before pitch resampling. Divide by pitch to
    // express the requested envelope shift on the final output frequency axis.
    if (mode == Formants::Custom) stretcher.setFormantScale(formants / pitch);

    constexpr size_t block = 2048;
    stretcher.setMaxProcessSize(block);
    // R3's analysis window is longer than some clips. Feed a trailing
    // silent pad for these clips, then retain only their intended duration.
    const size_t studyFrames = std::max(frames, static_cast<size_t>(std::max(8192, rate / 6)));
    const auto outputFrames = static_cast<size_t>(std::llround(frames / tempo));
    size_t written = 0;
    stretcher.setExpectedInputDuration(studyFrames);
    std::vector<float> interleaved(block * channels);
    std::vector<std::vector<float>> planes(channels, std::vector<float>(block));
    std::vector<const float *> in(channels);
    std::vector<float *> out(channels);
    for (int ch = 0; ch < channels; ++ch) in[ch] = out[ch] = planes[ch].data();
    auto drain = [&] {
        for (int available = stretcher.available(); available > 0; available = stretcher.available()) {
            const auto count = stretcher.retrieve(out.data(), std::min(block, static_cast<size_t>(available)));
            if (!count) throw std::runtime_error("Cannot retrieve Studio PCM");
            for (size_t i = 0; i < count; ++i) {
                for (int ch = 0; ch < channels; ++ch) {
                    float value = out[ch][i];
                    interleaved[i * channels + ch] = std::isfinite(value) ? value : 0;
                }
            }
            const size_t keep = std::min(count, outputFrames - written);
            written += keep;
            if (!target.write(reinterpret_cast<char *>(interleaved.data()), keep * stride)) {
                throw std::runtime_error("Cannot write output PCM");
            }
        }
    };
    for (int pass = 0; pass < 2; ++pass) {
        source.seekg(0);
        for (size_t pos = 0; pos < studyFrames;) {
            if (!active((pass + double(pos) / studyFrames) / 2)) {
                throw std::runtime_error("Studio processing cancelled");
            }
            const auto count = std::min(block, studyFrames - pos);
            const auto valid = pos < frames ? std::min(count, frames - pos) : 0;
            if (valid && !source.read(reinterpret_cast<char *>(interleaved.data()), valid * stride)) {
                throw std::runtime_error("Cannot read input PCM");
            }
            std::fill(interleaved.begin() + valid * channels, interleaved.end(), 0);
            for (size_t i = 0; i < count; ++i) {
                for (int ch = 0; ch < channels; ++ch) {
                    const float value = interleaved[i * channels + ch];
                    planes[ch][i] = std::isfinite(value) ? value : 0;
                }
            }
            pos += count;
            if (pass == 0) stretcher.study(in.data(), count, pos == studyFrames);
            else {
                stretcher.process(in.data(), count, pos == studyFrames);
                drain();
            }
        }
    }
    target.flush();
    if (!target) throw std::runtime_error("Cannot finish output PCM");
}


void tonekeep::correctVoice(const std::string &input, const std::string &output,
                            const std::string &plan, int rate, int channels, bool preserve,
                            const std::function<bool(double)> &active) {
    if (rate < 8000 || rate > 384000 || channels < 1 || channels > 32) {
        throw std::invalid_argument("Invalid correction PCM format");
    }
    std::ifstream source(input, std::ios::binary | std::ios::ate);
    std::ifstream control(plan, std::ios::binary);
    const auto bytes = source.tellg();
    const size_t stride = sizeof(float) * channels;
    if (bytes <= 0 || bytes % stride != 0 || !control) throw std::runtime_error("Invalid correction input");
    const auto frames = static_cast<unsigned long long>(bytes) / stride;
    source.seekg(0);
    std::ofstream target(output, std::ios::binary | std::ios::trunc);
    if (!target) throw std::runtime_error("Cannot open corrected PCM");
    auto options = RubberBandStretcher::OptionProcessRealTime | RubberBandStretcher::OptionEngineFiner |
                   RubberBandStretcher::OptionPitchHighConsistency | RubberBandStretcher::OptionChannelsTogether |
                   RubberBandStretcher::OptionThreadingNever;
    if (preserve) options |= RubberBandStretcher::OptionFormantPreserved;
    float prior = 1, next = 1;
    auto scale = [&](float &value) {
        float sample;
        if (control.read(reinterpret_cast<char *>(&sample), sizeof(sample))) {
            value = sample >= 0.89f && sample <= 1.13f ? sample : 1;
        } else value = 1;
    };
    scale(prior);
    scale(next);
    RubberBandStretcher stretcher(rate, channels, options, 1, prior);
    if (stretcher.getEngineVersion() != 3) throw std::runtime_error("Rubber Band R3 unavailable");
    constexpr size_t block = 256;
    stretcher.setMaxProcessSize(block);
    const auto pad = stretcher.getPreferredStartPad();
    auto discard = stretcher.getStartDelay();
    std::vector<float> interleaved(block * channels);
    std::vector<std::vector<float>> planes(channels, std::vector<float>(block)),
                                   shifted(channels, std::vector<float>(block));
    std::vector<const float *> in(channels);
    std::vector<float *> out(channels);
    for (int ch = 0; ch < channels; ++ch) {
        in[ch] = planes[ch].data();
        out[ch] = shifted[ch].data();
    }
    unsigned long long written = 0, timeline = 0;
    const unsigned long long total = pad + frames + std::max<size_t>(pad, rate / 5);
    for (unsigned long long offset = 0; offset < total && written < frames;) {
        if (!active(std::min(1.0, double(offset) / total))) throw std::runtime_error("Studio processing cancelled");
        std::fill(interleaved.begin(), interleaved.end(), 0);
        const auto time = offset < pad ? 0 : offset - pad;
        const auto count = static_cast<size_t>(offset < pad ? std::min<unsigned long long>(block, pad - offset)
                         : time < frames ? std::min<unsigned long long>(block, frames - time)
                         : std::min<unsigned long long>(block, total - offset));
        if (offset >= pad && time < frames && !source.read(reinterpret_cast<char *>(interleaved.data()), count * stride)) {
            throw std::runtime_error("Cannot read correction PCM");
        }
        for (size_t i = 0; i < count; ++i) for (int ch = 0; ch < channels; ++ch) {
            const float value = interleaved[i * channels + ch];
            planes[ch][i] = std::isfinite(value) ? value : 0;
        }
        const double hop = std::max(0.0, (double(time) + count / 2.0) * 50 / rate - 1);
        while (timeline + 1 <= hop) { prior = next; scale(next); ++timeline; }
        stretcher.setPitchScale(prior + (next - prior) * (hop - timeline));
        offset += count;
        stretcher.process(in.data(), count, offset == total);
        for (int available = stretcher.available(); available > 0 && written < frames; available = stretcher.available()) {
            size_t read = stretcher.retrieve(out.data(), std::min(block, static_cast<size_t>(available)));
            if (!read) throw std::runtime_error("Cannot retrieve corrected PCM");
            const size_t first = std::min(discard, read);
            discard -= first;
            const size_t keep = std::min<unsigned long long>(read - first, frames - written);
            for (size_t i = 0; i < keep; ++i) for (int ch = 0; ch < channels; ++ch) {
                const float sample = shifted[ch][first + i];
                interleaved[i * channels + ch] = std::isfinite(sample) ? sample : 0;
            }
            written += keep;
            if (keep && !target.write(reinterpret_cast<char *>(interleaved.data()), keep * stride)) {
                throw std::runtime_error("Cannot write corrected PCM");
            }
        }
    }
    target.flush();
    if (!target || written != frames) throw std::runtime_error("Cannot finish corrected PCM");
}
