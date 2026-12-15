#pragma once
#include "process.hpp"
namespace tk {
Track probe(const fs::path &path, std::stop_token stop = {});
void extractArtwork(Track &track, const fs::path &cache, std::stop_token stop = {});
std::vector<SearchResult> search(std::string_view query, bool soundcloud, bool playlist,
                                 std::stop_token stop = {});
std::string validateUrl(std::string_view url);
std::vector<std::wstring> ytdlpBase();
std::wstring pitchFilter(const Pitch &settings);
std::vector<std::wstring> pitchShiftArgs(const fs::path &source, const fs::path &intermediate,
                                         const Pitch &settings, double previewStart = -1);
std::vector<std::wstring> pitchExportArgs(const fs::path &source, const fs::path &intermediate,
                                          const fs::path &output, const Pitch &settings, double gain);
double gainForPeak(std::string_view log);
fs::path renderPitch(const fs::path &source, const fs::path &work, const Pitch &settings,
                     std::stop_token stop, std::function<void(double, std::string_view)> progress,
                     double previewStart = -1);
std::vector<float> waveform(const Track &track, std::stop_token stop = {});
Json searchLyrics(const Json& query,std::stop_token stop);
std::string updateDownloader(std::stop_token stop = {});
} // namespace tk
