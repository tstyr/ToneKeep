#pragma once
#include <functional>
#include <string>

namespace tonekeep {
enum class Formants { Preserve, FollowPitch, Custom };

// Float32 little-endian PCM, interleaved in both files.
void renderVoice(const std::string &input, const std::string &output, int rate, int channels,
                 double pitch, double tempo, Formants mode, double formants,
                 const std::function<bool(double)> &active);
}

namespace tonekeep {
void correctVoice(const std::string &input, const std::string &output, const std::string &plan,
                  int rate, int channels, bool preserve,
                  const std::function<bool(double)> &active);
}
