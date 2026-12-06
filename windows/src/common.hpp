#pragma once
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <filesystem>
#include <functional>
#include <iomanip>
#include <json.hpp>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <set>
#include <span>
#include <sstream>
#include <stdexcept>
#include <stop_token>
#include <string>
#include <thread>
#include <utility>
#include <vector>
#include <windows.h>
#include <wrl/client.h>
namespace tk {
namespace fs = std::filesystem;
using Json = nlohmann::json;
using Microsoft::WRL::ComPtr;
extern ULONGLONG appStartTick;
std::string utf8(std::wstring_view s);
std::wstring wide(std::string_view s);
std::wstring winError(DWORD code = GetLastError());
void check(HRESULT hr, const char *operation);
std::string guid();
std::string sha256(const fs::path &path);
std::string pathKey(const fs::path &path);
fs::path executableDir();
fs::path dataDir();
fs::path tool(std::wstring_view name);
std::string readFile(const fs::path &path, size_t limit = 16 * 1024 * 1024);
void atomicWrite(const fs::path &path, std::string_view data);
std::wstring timeText(double seconds);
std::string safeName(std::string value);
bool audioFile(const fs::path &path);
int64_t unixTime();
struct Handle {
    HANDLE value = nullptr;
    Handle() = default;
    explicit Handle(HANDLE h) : value(h) {}
    ~Handle() {
        reset();
    }
    Handle(const Handle &) = delete;
    Handle &operator=(const Handle &) = delete;
    Handle(Handle &&h) noexcept : value(h.release()) {}
    Handle &operator=(Handle &&h) noexcept {
        reset(h.release());
        return *this;
    }
    void reset(HANDLE h = nullptr) {
        if (value && value != INVALID_HANDLE_VALUE)
            CloseHandle(value);
        value = h;
    }
    HANDLE release() {
        return std::exchange(value, nullptr);
    }
    operator HANDLE() const {
        return value;
    }
    explicit operator bool() const {
        return value && value != INVALID_HANDLE_VALUE;
    }
};
struct ComApartment {
    HRESULT result = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    ~ComApartment() {
        if (SUCCEEDED(result))
            CoUninitialize();
    }
};
struct Track {
    int64_t id = 0;
    std::string path, title, artist, album, codec, art, lyrics;
    double duration = 0;
    int rate = 0, channels = 0;
    int64_t bytes = 0, modified = 0, added = 0, lastPlayed = 0, plays = 0;
    bool favorite = false, present = true;
};
struct SearchResult {
    std::string title, artist, url, id, site, thumbnail;
    double duration = 0;
};
struct Pitch {
    int semitones = 0;
    bool formants = true;
    std::string format = "flac";
};
struct Job {
    int64_t id = 0;
    std::string kind, input, title, state, message, output, token, group;
    Json options = Json::object();
    double progress = -1;
};
struct Lyric {
    double seconds;
    std::string text;
};
std::vector<Lyric> parseLrc(std::string_view text);
} // namespace tk
