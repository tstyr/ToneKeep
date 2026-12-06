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
    stretcher.setExpectedInputDuration(frames);
    std::vector<float> interleaved(block * channels);
    std::vector<std::vector<float>> planes(channels, std::vector<float>(block));
    std::vector<const float *> in(channels);
    std::vector<float *> out(channels);
    for (int ch = 0; ch < channels; ++ch) in[ch] = out[ch] = planes[ch].data();
    auto drain = [&] {
        while (stretcher.available() > 0) {
            const auto count = stretcher.retrieve(out.data(), block);
            if (!count) throw std::runtime_error("Cannot retrieve Studio PCM");
            for (size_t i = 0; i < count; ++i) {
                for (int ch = 0; ch < channels; ++ch) {
                    float value = out[ch][i];
                    interleaved[i * channels + ch] = std::isfinite(value) ? value : 0;
                }
            }
            if (!target.write(reinterpret_cast<char *>(interleaved.data()), count * stride)) {
                throw std::runtime_error("Cannot write output PCM");
            }
        }
    };
    for (int pass = 0; pass < 2; ++pass) {
        source.seekg(0);
        for (size_t pos = 0; pos < frames;) {
            if (!active((pass + double(pos) / frames) / 2)) {
                throw std::runtime_error("Studio processing cancelled");
            }
            const auto count = std::min(block, frames - pos);
            if (!source.read(reinterpret_cast<char *>(interleaved.data()), count * stride)) {
                throw std::runtime_error("Cannot read input PCM");
            }
            for (size_t i = 0; i < count; ++i) {
                for (int ch = 0; ch < channels; ++ch) {
                    const float value = interleaved[i * channels + ch];
                    planes[ch][i] = std::isfinite(value) ? value : 0;
                }
            }
            pos += count;
            if (pass == 0) stretcher.study(in.data(), count, pos == frames);
            else {
                stretcher.process(in.data(), count, pos == frames);
                drain();
            }
        }
    }
    target.flush();
    if (!target) throw std::runtime_error("Cannot finish output PCM");
}
