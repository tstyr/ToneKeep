#include "common.hpp"
#include <bcrypt.h>
#include <fstream>
#include <iomanip>
#include <regex>
#include <set>
#include <shlobj.h>
#include <sstream>
namespace tk {
ULONGLONG appStartTick = 0;
std::string utf8(std::wstring_view s) {
    if (s.empty())
        return {};
    int n = WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, s.data(), (int)s.size(), nullptr, 0, nullptr,
                                nullptr);
    if (!n)
        throw std::runtime_error("Invalid Unicode text");
    std::string result(n, '\0');
    WideCharToMultiByte(CP_UTF8, WC_ERR_INVALID_CHARS, s.data(), (int)s.size(), result.data(), n, nullptr,
                        nullptr);
    return result;
}
std::wstring wide(std::string_view s) {
    if (s.empty())
        return {};
    int n = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, s.data(), (int)s.size(), nullptr, 0);
    if (!n)
        throw std::runtime_error("Invalid UTF-8 text");
    std::wstring result(n, L'\0');
    MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, s.data(), (int)s.size(), result.data(), n);
    return result;
}
std::wstring winError(DWORD code) {
    wchar_t *text = nullptr;
    FormatMessageW(FORMAT_MESSAGE_ALLOCATE_BUFFER | FORMAT_MESSAGE_FROM_SYSTEM |
                       FORMAT_MESSAGE_IGNORE_INSERTS,
                   nullptr, code, 0, (LPWSTR)&text, 0, nullptr);
    std::wstring result = text ? text : L"Windows error";
    LocalFree(text);
    return result;
}
void check(HRESULT hr, const char *operation) {
    if (FAILED(hr)) {
        std::ostringstream code;
        code << std::hex << (unsigned)hr;
        throw std::runtime_error(std::string(operation) + " [" + code.str() +
                                 "]: " + utf8(winError((DWORD)hr)));
    }
}
std::string guid() {
    GUID value{};
    check(CoCreateGuid(&value), "Create identifier");
    wchar_t s[40]{};
    StringFromGUID2(value, s, 40);
    return utf8(std::wstring(s + 1, 36));
}
std::string pathKey(const fs::path &path) {
    auto full = fs::absolute(path).lexically_normal().wstring();
    int n = LCMapStringEx(LOCALE_NAME_INVARIANT, LCMAP_UPPERCASE, full.data(), (int)full.size(), nullptr, 0,
                          nullptr, nullptr, 0);
    std::wstring upper(n, L'\0');
    LCMapStringEx(LOCALE_NAME_INVARIANT, LCMAP_UPPERCASE, full.data(), (int)full.size(), upper.data(), n,
                  nullptr, nullptr, 0);
    return utf8(upper);
}
fs::path executableDir() {
    std::wstring buffer(32768, L'\0');
    DWORD n = GetModuleFileNameW(nullptr, buffer.data(), (DWORD)buffer.size());
    buffer.resize(n);
    return fs::path(buffer).parent_path();
}
fs::path dataDir() {
    wchar_t overrideDir[32768]{};
    DWORD n = GetEnvironmentVariableW(L"TONEKEEP_DATA_DIR", overrideDir, 32768);
    fs::path root;
    if (n && n < 32768)
        root = overrideDir;
    else if (fs::exists(executableDir() / L"portable.mode"))
        root = executableDir() / L"data";
    else {
        PWSTR p = nullptr;
        check(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &p), "LocalAppData");
        root = fs::path(p) / L"ToneKeep";
        CoTaskMemFree(p);
    }
    fs::create_directories(root);
    return root;
}
fs::path tool(std::wstring_view name) {
    auto verified = [](const fs::path &path) {
        static std::mutex mutex;
        static std::map<std::wstring, std::pair<fs::file_time_type, uintmax_t>> cache;
        std::lock_guard lock(mutex);
        auto modified = fs::last_write_time(path);
        auto bytes = fs::file_size(path);
        auto found = cache.find(path.wstring());
        if (found != cache.end() && found->second == std::pair(modified, bytes))
            return path;
        auto manifest = Json::parse(readFile(path.parent_path() / L"SHA256SUMS.json", 65536));
        auto file = utf8(path.filename().wstring());
        if (!manifest.contains(file) || !manifest[file].is_string() ||
            sha256(path) != manifest[file].get<std::string>())
            throw std::runtime_error("同梱エンジンのSHA-256が一致しません。ZIPを展開し直してください。");
        cache[path.wstring()] = {modified, bytes};
        return path;
    };
    if (name == L"yt-dlp.exe") {
        auto updated = dataDir() / L"engines" / L"yt-dlp.exe",
             stamp = dataDir() / L"engines" / L"yt-dlp.sha256";
        if (fs::is_regular_file(updated) && fs::is_regular_file(stamp) &&
            sha256(updated) == readFile(stamp, 128))
            return updated;
    }
    auto bundled = executableDir() / L"tools" / name;
    if (fs::is_regular_file(bundled))
        return verified(bundled);
    wchar_t env[32768]{};
    DWORD n = GetEnvironmentVariableW(L"TONEKEEP_TOOLS", env, 32768);
    if (n && n < 32768 && fs::is_regular_file(fs::path(env) / name))
        return verified(fs::path(env) / name);
    throw std::runtime_error(utf8(name) + " が見つかりません。配布ZIPをすべて展開してください。");
}
std::string readFile(const fs::path &path, size_t limit) {
    std::ifstream in(path, std::ios::binary);
    if (!in)
        throw std::runtime_error("ファイルを開けません: " + utf8(path.filename().wstring()));
    auto size = fs::file_size(path);
    if (size > limit)
        throw std::runtime_error("ファイルが大きすぎます。");
    std::string result((size_t)size, '\0');
    if (!in.read(result.data(), result.size()))
        throw std::runtime_error("ファイルの読み込みに失敗しました。");
    return result;
}
void atomicWrite(const fs::path &path, std::string_view data) {
    fs::create_directories(path.parent_path());
    auto temp = path;
    temp += L"." + wide(guid()) + L".tmp";
    try {
        std::ofstream out(temp, std::ios::binary);
        out.write(data.data(), data.size());
        out.close();
        if (!out)
            throw std::runtime_error("保存先へ書き込めません。");
        if (!MoveFileExW(temp.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH))
            throw std::runtime_error(utf8(winError()));
    } catch (...) {
        std::error_code ec;
        fs::remove(temp, ec);
        throw;
    }
}
std::string sha256(const fs::path &path) {
    BCRYPT_ALG_HANDLE alg{};
    BCRYPT_HASH_HANDLE hash{};
    if (BCryptOpenAlgorithmProvider(&alg, BCRYPT_SHA256_ALGORITHM, nullptr, 0) < 0)
        throw std::runtime_error("SHA-256 unavailable");
    DWORD size{}, count{};
    BCryptGetProperty(alg, BCRYPT_OBJECT_LENGTH, (PUCHAR)&size, sizeof(size), &count, 0);
    std::vector<unsigned char> object(size);
    if (BCryptCreateHash(alg, &hash, object.data(), size, nullptr, 0, 0) < 0) {
        BCryptCloseAlgorithmProvider(alg, 0);
        throw std::runtime_error("SHA-256 failed");
    }
    try {
        std::ifstream in(path, std::ios::binary);
        if (!in)
            throw std::runtime_error("Cannot open checksum input");
        char buffer[65536];
        while (in.read(buffer, sizeof buffer) || in.gcount())
            if (BCryptHashData(hash, (PUCHAR)buffer, (ULONG)in.gcount(), 0) < 0)
                throw std::runtime_error("SHA-256 failed");
        if (!in.eof())
            throw std::runtime_error("Checksum read failed");
        unsigned char digest[32]{};
        if (BCryptFinishHash(hash, digest, sizeof digest, 0) < 0)
            throw std::runtime_error("SHA-256 failed");
        std::ostringstream out;
        for (auto b : digest)
            out << std::hex << std::setw(2) << std::setfill('0') << (int)b;
        BCryptDestroyHash(hash);
        BCryptCloseAlgorithmProvider(alg, 0);
        return out.str();
    } catch (...) {
        BCryptDestroyHash(hash);
        BCryptCloseAlgorithmProvider(alg, 0);
        throw;
    }
}
std::wstring timeText(double seconds) {
    if (!std::isfinite(seconds) || seconds < 0)
        seconds = 0;
    int64_t v = (int64_t)seconds;
    wchar_t b[64];
    swprintf_s(b, L"%lld:%02lld", v / 60, v % 60);
    return b;
}
std::string safeName(std::string value) {
    auto s = wide(value);
    for (auto &c : s)
        if (c < 32 || std::wstring_view(L"\\/:*?\"<>|").find(c) != std::wstring_view::npos)
            c = L'_';
    if (s.size() > 100) {
        s.resize(100);
        if (s.back() >= 0xd800 && s.back() <= 0xdbff)
            s.pop_back();
    }
    while (!s.empty() && (s.back() == L' ' || s.back() == L'.'))
        s.pop_back();
    if (s.empty())
        s = L"audio";
    // A prefix also avoids all reserved DOS device names, including names with extensions.
    return utf8(L"ToneKeep " + s);
}
bool audioFile(const fs::path &p) {
    auto e = p.extension().wstring();
    for (auto &c : e)
        c = (wchar_t)towlower(c);
    return std::set<std::wstring>{L".flac", L".wav",  L".mp3", L".m4a",  L".aac", L".opus", L".ogg",
                                  L".wma",  L".aiff", L".aif", L".alac", L".mp4", L".webm"}
        .contains(e);
}
int64_t unixTime() {
    return std::chrono::duration_cast<std::chrono::seconds>(
               std::chrono::system_clock::now().time_since_epoch())
        .count();
}
std::vector<Lyric> parseLrc(std::string_view text) {
    std::vector<Lyric> result;
    std::istringstream in{std::string(text)};
    std::string line;
    std::regex stamp(R"(\[(\d{1,4}):(\d{2})(?:[\.:](\d{1,3}))?\])");
    double offset = 0;
    std::smatch m;
    std::regex offsetTag(R"(\[offset:([+-]?\d+)\])");
    auto all = std::string(text);
    if (std::regex_search(all, m, offsetTag))
        offset = std::stod(m[1].str()) / 1000.;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r')
            line.pop_back();
        auto begin = std::sregex_iterator(line.begin(), line.end(), stamp), end = std::sregex_iterator();
        auto content = std::regex_replace(line, stamp, "");
        content = std::regex_replace(content, std::regex(R"(<\d+:\d{2}(?:\.\d+)?>)"), "");
        for (auto i = begin; i != end; ++i) {
            auto f = (*i)[3].str();
            double fraction = f.empty() ? 0 : std::stod(f) / std::pow(10., (double)f.size());
            double sec = std::stod((*i)[1].str()) * 60 + std::stod((*i)[2].str()) + fraction + offset;
            if (std::stod((*i)[2].str()) < 60)
                result.push_back({std::max(0., sec), content});
        }
    }
    std::stable_sort(result.begin(), result.end(), [](auto &a, auto &b) { return a.seconds < b.seconds; });
    return result;
}
} // namespace tk
