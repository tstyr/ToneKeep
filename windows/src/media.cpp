#include "media.hpp"
#include <iomanip>
#include <regex>
#include <sstream>
#include <winhttp.h>
namespace tk {
namespace {
std::string text(const Json &j, const char *key, std::string fallback = {}) {
    auto i = j.find(key);
    return i != j.end() && i->is_string() ? i->get<std::string>() : fallback;
}
double number(const Json &j, const char *key, double fallback = 0) {
    auto i = j.find(key);
    if (i == j.end())
        return fallback;
    if (i->is_number())
        return i->get<double>();
    if (i->is_string())
        try {
            return std::stod(i->get<std::string>());
        } catch (...) {
        }
    return fallback;
}
std::wstring numeric(double n) {
    std::wostringstream s;
    s.imbue(std::locale::classic());
    s << std::fixed << std::setprecision(12) << n;
    return s.str();
}
std::vector<std::wstring> base() {
    return {L"-nostdin", L"-hide_banner", L"-nostats", L"-y", L"-progress", L"pipe:1"};
}
void input(std::vector<std::wstring> &a, const fs::path &path) {
    a.insert(a.end(), {L"-protocol_whitelist", L"file,pipe", L"-i", path.wstring()});
}
void ok(const ProcessResult &r, std::string_view operation) {
    if (r.code) {
        std::string error = r.output;
        auto at = error.rfind('\n', error.size() > 2 ? error.size() - 2 : 0);
        if (at != std::string::npos)
            error = error.substr(at + 1);
        if (error.size() > 500)
            error = error.substr(error.size() - 500);
        error = std::regex_replace(error, std::regex("https?://[^\\s]+"), "[URL]");
        throw std::runtime_error(std::string(operation) + "に失敗しました（" + std::to_string(r.code) +
                                 "）\n" + error);
    }
}
} // namespace
Track probe(const fs::path &path, std::stop_token stop) {
    if (!fs::is_regular_file(path))
        throw std::runtime_error("音声ファイルが見つかりません。");
    auto r = runProcess(tool(L"ffprobe.exe"),
                        {L"-v", L"error", L"-protocol_whitelist", L"file,pipe", L"-show_format",
                         L"-show_streams", L"-of", L"json", path.wstring()},
                        stop, std::chrono::seconds(25));
    ok(r, "音源の読み込み");
    auto j = Json::parse(r.output);
    Track t;
    t.path = utf8(fs::absolute(path).lexically_normal().wstring());
    t.title = utf8(path.stem().wstring());
    t.bytes = (int64_t)fs::file_size(path);
    t.modified = fs::last_write_time(path).time_since_epoch().count();
    if (j.contains("format")) {
        auto &f = j["format"];
        t.duration = number(f, "duration");
        auto tags = f.value("tags", Json::object());
        t.title = text(tags, "title", t.title);
        t.artist = text(tags, "artist", text(tags, "ARTIST"));
        t.album = text(tags, "album", text(tags, "ALBUM"));
        t.lyrics = text(tags, "lyrics", text(tags, "LYRICS", text(tags, "unsyncedlyrics")));
    }
    bool audio = false;
    for (auto &s : j.value("streams", Json::array()))
        if (text(s, "codec_type") == "audio") {
            t.rate = (int)number(s, "sample_rate");
            t.channels = (int)number(s, "channels");
            t.codec = text(s, "codec_name");
            if (t.duration <= 0)
                t.duration = number(s, "duration");
            audio = true;
            break;
        }
    if (!audio || t.rate < 8000 || t.rate > 384000 || t.channels < 1 || t.channels > 32 ||
        !std::isfinite(t.duration) || t.duration < 0)
        throw std::runtime_error("対応する音声トラックがありません。");
    // A sidecar has precedence over embedded lyrics. Loading it never makes a network request.
    auto lrc = path;
    lrc.replace_extension(L".lrc");
    if (fs::is_regular_file(lrc))
        t.lyrics = readFile(lrc, 1024 * 1024);
    return t;
}
void extractArtwork(Track &t, const fs::path &cache, std::stop_token stop) {
    auto folder = fs::path(wide(t.path)).parent_path();
    for (auto name : {L"cover.jpg", L"folder.jpg", L"cover.png"})
        if (fs::is_regular_file(folder / name)) {
            t.art = utf8((folder / name).wstring());
            return;
        }
    fs::create_directories(cache);
    auto output = cache / (wide(std::to_string(std::hash<std::string>{}(pathKey(wide(t.path)))) + "-" +
                                std::to_string(t.bytes) + "-" + std::to_string(t.modified)) +
                           L".jpg");
    if (fs::is_regular_file(output)) {
        t.art = utf8(output.wstring());
        return;
    }
    auto temp = output;
    temp += L".part.jpg";
    auto r = runProcess(tool(L"ffmpeg.exe"),
                        {L"-nostdin", L"-hide_banner", L"-v", L"error", L"-y", L"-protocol_whitelist",
                         L"file,pipe", L"-i", wide(t.path), L"-map", L"0:v:0", L"-frames:v", L"1", L"-vf",
                         L"scale=600:600:force_original_aspect_ratio=decrease", temp.wstring()},
                        stop, std::chrono::seconds(25));
    if (!r.code && fs::is_regular_file(temp)) {
        std::error_code ec;
        fs::rename(temp, output, ec);
        if (!ec)
            t.art = utf8(output.wstring());
    }
    std::error_code ec;
    fs::remove(temp, ec);
}
std::string validateUrl(std::string_view value) {
    if (value.size() > 8192 || value.find_first_of("\r\n\0", 0, 3) != std::string_view::npos)
        throw std::runtime_error("URLが正しくありません。");
    auto w = wide(value);
    URL_COMPONENTS c{sizeof(c)};
    c.dwSchemeLength = c.dwHostNameLength = c.dwUserNameLength = c.dwPasswordLength = (DWORD)-1;
    if (!WinHttpCrackUrl(w.c_str(), (DWORD)w.size(), 0, &c) ||
        (c.nScheme != INTERNET_SCHEME_HTTP && c.nScheme != INTERNET_SCHEME_HTTPS) || !c.dwHostNameLength ||
        c.dwUserNameLength || c.dwPasswordLength)
        throw std::runtime_error("HTTPまたはHTTPSのURLを入力してください。");
    std::wstring host(c.lpszHostName, c.dwHostNameLength);
    std::transform(host.begin(), host.end(), host.begin(), [](wchar_t x) { return (wchar_t)towlower(x); });
    if (host == L"spotify.com" || host.ends_with(L".spotify.com") || host == L"spotify.link" ||
        host == L"music.apple.com")
        throw std::runtime_error("保護された配信サービスの音源取得には対応していません。");
    return std::string(value);
}
std::vector<std::wstring> ytdlpBase() {
    return {L"--ignore-config",
            L"--no-warnings",
            L"--no-colors",
            L"--socket-timeout",
            L"20",
            L"--retries",
            L"3",
            L"--fragment-retries",
            L"3",
            L"--no-cache-dir",
            L"--ffmpeg-location",
            tool(L"ffmpeg.exe").parent_path().wstring(),
            L"--js-runtimes",
            L"deno:" + tool(L"deno.exe").wstring()};
}
std::vector<SearchResult> search(std::string_view q, bool soundcloud, bool playlist, std::stop_token stop) {
    if (q.empty())
        return {};
    std::string target(q);
    if (q.starts_with("http://") || q.starts_with("https://"))
        target = validateUrl(q);
    else
        target = (soundcloud ? "scsearch24:" : "ytsearch24:") + target;
    auto a = ytdlpBase();
    a.insert(a.end(),
             {playlist ? L"--yes-playlist" : L"--no-playlist", L"--flat-playlist", L"--playlist-end",
              playlist ? L"1000" : L"24", L"--skip-download", L"--dump-single-json", L"--", wide(target)});
    auto r = runProcess(tool(L"yt-dlp.exe"), a, stop, std::chrono::seconds(90));
    ok(r, "検索");
    auto j = Json::parse(r.output);
    auto entries = j.value("entries", Json::array());
    if (entries.empty() && !j.contains("entries"))
        entries.push_back(j);
    std::vector<SearchResult> v;
    std::set<std::string> seen;
    for (auto &e : entries) {
        if (!e.is_object() || e.value("is_live", false))
            continue;
        SearchResult t;
        t.title = text(e, "title");
        t.artist = text(e, "artist", text(e, "uploader", text(e, "channel")));
        t.id = text(e, "id");
        t.site = text(e, "ie_key", text(e, "extractor_key"));
        t.thumbnail = text(e, "thumbnail");
        if(t.thumbnail.empty() && e.contains("thumbnails") && e["thumbnails"].is_array() && !e["thumbnails"].empty() && e["thumbnails"].back().is_object())t.thumbnail=text(e["thumbnails"].back(),"url");
        if(t.thumbnail.empty() && t.site.find("Youtube")!=std::string::npos && t.id.size()==11 && t.id.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-")==std::string::npos)t.thumbnail="https://i.ytimg.com/vi/"+t.id+"/mqdefault.jpg";
        t.duration = number(e, "duration");
        t.url = text(e, "webpage_url", text(e, "url"));
        if (!t.url.starts_with("http") && t.site.find("Youtube") != std::string::npos)
            t.url = "https://www.youtube.com/watch?v=" + t.id;
        try {
            validateUrl(t.url);
        } catch (...) {
            continue;
        }
        if (seen.insert(t.url).second)
            v.push_back(std::move(t));
    }
    return v;
}
std::wstring pitchFilter(const Pitch &p) {
    if (p.semitones < -12 || p.semitones > 12)
        throw std::runtime_error("キーは±12半音で指定してください。");
    return L"rubberband=tempo=1:pitch=" + numeric(std::pow(2., p.semitones / 12.)) +
           L":transients=crisp:detector=compound:phase=laminar:window=standard:smoothing=off:formant=" +
           (p.formants ? L"preserved" : L"shifted") + L":pitchq=quality:channels=together";
}
std::vector<std::wstring> pitchShiftArgs(const fs::path &source, const fs::path &mid, const Pitch &p,
                                         double start) {
    auto a = base();
    a.insert(a.end(), {L"-v", L"error"});
    if (start >= 0) {
        a.push_back(L"-ss");
        a.push_back(numeric(start));
    }
    input(a, source);
    if (start >= 0)
        a.insert(a.end(), {L"-t", L"20"});
    a.insert(a.end(), {L"-map", L"0:a:0", L"-vn", L"-af", pitchFilter(p), L"-c:a", L"pcm_f32le", L"-rf64",
                       L"auto", mid.wstring()});
    return a;
}
double gainForPeak(std::string_view log) {
    std::string s(log);
    std::regex p(R"(Peak level dB:\s*(-?\d+(?:\.\d+)?))");
    double peak = -INFINITY;
    for (auto i = std::sregex_iterator(s.begin(), s.end(), p); i != std::sregex_iterator(); ++i)
        peak = std::max(peak, std::stod((*i)[1].str()));
    return peak > -.1 ? std::pow(10., (-.1 - peak) / 20.) : 1.;
}
std::vector<std::wstring> pitchExportArgs(const fs::path &source, const fs::path &mid, const fs::path &output,
                                          const Pitch &p, double gain) {
    if (!std::isfinite(gain) || gain <= 0 || gain > 1)
        throw std::runtime_error("Invalid gain");
    auto a = base();
    a.insert(a.end(), {L"-v", L"error"});
    input(a, mid);
    input(a, source);
    if (p.format != "flac" && p.format != "wav")
        gain *= std::pow(10., -2. / 20.);
    a.insert(a.end(), {L"-map", L"0:a:0", L"-map_metadata", L"1", L"-map_chapters", L"-1", L"-vn", L"-af",
                       L"volume=" + numeric(gain)});
    if (p.format == "flac")
        a.insert(a.end(), {L"-c:a", L"flac", L"-sample_fmt", L"s32", L"-bits_per_raw_sample", L"24",
                           L"-compression_level", L"5"});
    else if (p.format == "wav")
        a.insert(a.end(), {L"-c:a", L"pcm_s24le", L"-rf64", L"auto"});
    else if (p.format == "mp3")
        a.insert(a.end(), {L"-c:a", L"libmp3lame", L"-b:a", L"320k", L"-ar", L"48000", L"-ac", L"2",
                           L"-id3v2_version", L"3"});
    else if (p.format == "m4a")
        a.insert(a.end(), {L"-c:a", L"aac", L"-b:a", L"256k", L"-ar", L"48000", L"-ac", L"2", L"-movflags",
                           L"+faststart"});
    else if (p.format == "opus")
        a.insert(a.end(), {L"-c:a", L"libopus", L"-b:a", L"192k", L"-vbr", L"on", L"-compression_level",
                           L"10", L"-ar", L"48000", L"-ac", L"2"});
    else if (p.format == "ogg")
        a.insert(a.end(), {L"-c:a", L"libvorbis", L"-q:a", L"8", L"-ar", L"48000", L"-ac", L"2"});
    else
        throw std::runtime_error("未対応の出力形式です。");
    a.push_back(output.wstring());
    return a;
}
fs::path renderPitch(const fs::path &source, const fs::path &work, const Pitch &p, std::stop_token stop,
                     std::function<void(double, std::string_view)> progress, double start) {
    fs::create_directories(work);
    auto t = probe(source, stop);
    double duration = start >= 0 ? std::min(20., std::max(0., t.duration - start)) : t.duration;
    auto space = fs::space(work);
    if (t.duration > 0 && space.available < (uint64_t)(duration * t.rate * t.channels * 7 + 32 * 1024 * 1024))
        throw std::runtime_error("保存先の空き容量が不足しています。");
    auto intermediate = work / L"pitched.wav", output = work / (L"audio." + wide(p.format));
    auto stage = [&](const std::vector<std::wstring> &args, double, double, std::string_view label) {
        progress(-1, label);
        auto r =
            runProcess(tool(L"ffmpeg.exe"), args, stop, std::chrono::hours(12), [&](std::string_view line) {
                if (line.starts_with("out_time_us=")) {
                    double sec;
                    try {
                        sec = std::stod(std::string(line.substr(12))) / 1e6;
                    } catch (...) {
                        return;
                    }
                    progress(duration > 0 ? std::clamp(sec / duration, 0., 1.) : -1, label);
                }
            });
        ok(r, label);
        return r;
    };
    stage(pitchShiftArgs(source, intermediate, p, start), 0, .78, "キー変更");
    auto peak = base();
    peak.insert(peak.end(), {L"-v", L"info"});
    input(peak, intermediate);
    peak.insert(peak.end(), {L"-map", L"0:a:0", L"-af",
                             L"astats=metadata=0:reset=0:measure_perchannel=none:measure_overall=Peak_level",
                             L"-f", L"null", L"-"});
    auto r = stage(peak, .78, .87, "ピーク測定");
    auto gain = gainForPeak(r.output);
    stage(pitchExportArgs(source, intermediate, output, p, gain), .87, 1, "書き出し");
    requireActive(stop);
    if (!fs::is_regular_file(output) || !fs::file_size(output))
        throw std::runtime_error("書き出した音源を確認できません。");
    return output;
}
std::vector<float> waveform(const Track &t, std::stop_token stop) {
    constexpr size_t bins = 900;
    std::vector<float> peaks(bins, 0);
    auto span = std::max(1., t.duration * 4000 / bins);
    size_t index = 0;
    std::vector<std::byte> pending;
    Process child(tool(L"ffmpeg.exe"),
                  {L"-nostdin",  L"-hide_banner", L"-v",        L"error", L"-protocol_whitelist",
                   L"file,pipe", L"-i",           wide(t.path), L"-map",  L"0:a:0",
                   L"-vn",       L"-ar",          L"4000",      L"-ac",   L"1",
                   L"-c:a",      L"pcm_f32le",    L"-f",        L"f32le", L"pipe:1"},
                  {}, false);
    std::byte data[32768];
    auto deadline = std::chrono::steady_clock::now() + std::chrono::minutes(15);
    for (;;) {
        requireActive(stop);
        if (std::chrono::steady_clock::now() > deadline)
            throw std::runtime_error("波形の解析がタイムアウトしました。");
        auto n = child.read(data);
        if (n) {
            pending.insert(pending.end(), data, data + n);
            size_t count = pending.size() / sizeof(float);
            for (size_t i = 0; i < count; ++i) {
                float x;
                memcpy(&x, pending.data() + i * sizeof(float), sizeof(float));
                if (std::isfinite(x))
                    peaks[std::min(bins - 1, (size_t)(index / span))] = std::max(
                        peaks[std::min(bins - 1, (size_t)(index / span))], std::min(1.f, std::abs(x)));
                ++index;
            }
            pending.erase(pending.begin(), pending.begin() + count * sizeof(float));
        } else if (!child.running())
            break;
        else
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    if (child.exitCode())
        throw std::runtime_error("波形を解析できません。");
    return peaks;
}
namespace {
std::string httpsGet(const std::wstring &url, size_t limit, std::stop_token stop) {
    struct Internet {
        HINTERNET h{};
        ~Internet() {
            if (h)
                WinHttpCloseHandle(h);
        }
    };
    URL_COMPONENTS parts{sizeof(parts)};
    parts.dwHostNameLength = parts.dwUrlPathLength = parts.dwExtraInfoLength = (DWORD)-1;
    if (!WinHttpCrackUrl(url.c_str(), (DWORD)url.size(), 0, &parts) || parts.nScheme != INTERNET_SCHEME_HTTPS)
        throw std::runtime_error("更新URLが正しくありません。");
    std::wstring host(parts.lpszHostName, parts.dwHostNameLength);
    if (host != L"api.github.com" && host != L"github.com" && host != L"lrclib.net")
        throw std::runtime_error("更新配信元が正しくありません。");
    static std::chrono::steady_clock::time_point nextLrc;
    const bool lyrics=host==L"lrclib.net";
    if(lyrics && std::chrono::steady_clock::now()<nextLrc)
        throw std::runtime_error("LRCLIBの待機時間が終わってから再試行してください。");
    Internet session{WinHttpOpen(L"ToneKeep/0.4 (https://github.com/tstyr/ToneKeep)", WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY, WINHTTP_NO_PROXY_NAME,
                                 WINHTTP_NO_PROXY_BYPASS, 0)};
    if (!session.h)
        throw std::runtime_error("通信を開始できません。");
    WinHttpSetTimeouts(session.h, 5000, 5000, 10000, 15000);
    Internet connection{WinHttpConnect(session.h, host.c_str(), parts.nPort, 0)};
    auto path = std::wstring(parts.lpszUrlPath, parts.dwUrlPathLength) +
                std::wstring(parts.lpszExtraInfo, parts.dwExtraInfoLength);
    Internet request{WinHttpOpenRequest(connection.h, L"GET", path.c_str(), nullptr, WINHTTP_NO_REFERER,
                                        WINHTTP_DEFAULT_ACCEPT_TYPES, WINHTTP_FLAG_SECURE)};
    DWORD policy = host==L"lrclib.net"?WINHTTP_OPTION_REDIRECT_POLICY_NEVER:WINHTTP_OPTION_REDIRECT_POLICY_DISALLOW_HTTPS_TO_HTTP;
    WinHttpSetOption(request.h, WINHTTP_OPTION_REDIRECT_POLICY, &policy, sizeof policy);
    requireActive(stop);
    if (!WinHttpSendRequest(request.h, WINHTTP_NO_ADDITIONAL_HEADERS, 0, WINHTTP_NO_REQUEST_DATA, 0, 0, 0) ||
        !WinHttpReceiveResponse(request.h, nullptr))
        throw std::runtime_error("更新ファイルを取得できません: " + utf8(winError()));
    DWORD status{}, length = sizeof status;
    if (!WinHttpQueryHeaders(request.h, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                             WINHTTP_HEADER_NAME_BY_INDEX, &status, &length, WINHTTP_NO_HEADER_INDEX))
        throw std::runtime_error("応答のステータスを読み込めません。");
    if(lyrics) {
        nextLrc=std::chrono::steady_clock::now()+std::chrono::milliseconds(400);
        if(status==429 || status==503) {
            wchar_t retry[128]{};
            DWORD size=sizeof retry;
            int64_t seconds=60;
            if(WinHttpQueryHeaders(request.h,WINHTTP_QUERY_CUSTOM,L"Retry-After",retry,&size,WINHTTP_NO_HEADER_INDEX)) {
                wchar_t* end=nullptr;
                auto secondsHeader=std::wcstoll(retry,&end,10);
                if(end!=retry&&!*end && secondsHeader>=0)seconds=std::clamp(secondsHeader,1LL,86400LL);
                else {
                    SYSTEMTIME target{},now{};
                    FILETIME expiry{},current{};
                    GetSystemTime(&now);
                    if(WinHttpTimeToSystemTime(retry,&target) && SystemTimeToFileTime(&target,&expiry) &&
                       SystemTimeToFileTime(&now,&current)){
                        auto ticks=[](FILETIME value){return ((int64_t)value.dwHighDateTime<<32) | value.dwLowDateTime;};
                        seconds=std::clamp((ticks(expiry)-ticks(current)+9999999)/10000000,1LL,86400LL);
                    }
                }
            }
            nextLrc=std::chrono::steady_clock::now()+std::chrono::seconds(seconds)+std::chrono::milliseconds(400);
            throw std::runtime_error("LRCLIB: HTTP "+std::to_string(status)+" · "+std::to_string(seconds)+"秒以上待ってください。");
        }
    }
    if(status!=200)throw std::runtime_error(std::string(lyrics?"LRCLIB: HTTP ":"更新サーバー: HTTP ")+std::to_string(status));
    std::string data;
    char buffer[65536];
    for (;;) {
        requireActive(stop);
        DWORD got = 0;
        if (!WinHttpReadData(request.h, buffer, sizeof buffer, &got))
            throw std::runtime_error("更新の通信が中断されました。");
        if (!got)
            break;
        if (data.size() + got > limit)
            throw std::runtime_error("更新ファイルが大きすぎます。");
        data.append(buffer, got);
    }
    return data;
}
} // namespace
Json searchLyrics(const Json& query,std::stop_token stop) {
    auto encode=[](std::string_view value) {
        std::wstring encoded;
        constexpr wchar_t hex[]=L"0123456789ABCDEF";
        for(unsigned char c:value) {
            if((c>='a'&&c<='z')||(c>='A'&&c<='Z')||(c>='0'&&c<='9')||c=='-'||c=='_'||c=='.'){
                encoded+=c;
            } else {encoded+=L'%';encoded+=hex[c>>4];encoded+=hex[c&15];}
        }
        return encoded;
    };
    std::wstring address=L"https://lrclib.net/api/search?";
    for(auto key:{"track_name","artist_name","album_name"}) {
        auto field=query.value(key,std::string{});
        if(field.size()>512)throw std::runtime_error("検索条件が長すぎます。");
        if(!field.empty())address+=wide(key)+L"="+encode(field)+L"&";
    }
    auto raw=Json::parse(httpsGet(address,1024*1024,stop));
    if(!raw.is_array())throw std::runtime_error("LRCLIBの応答を読み込めません。");
    Json result=Json::array();
    auto duration=query.value("duration",0.);
    for(auto& entry:raw) {
        if(!entry.is_object()||entry.value("instrumental",false))continue;
        auto plain=text(entry,"plainLyrics"),synced=text(entry,"syncedLyrics");
        if((plain.empty()&&synced.empty()) || plain.size()+synced.size()>128*1024)continue;
        result.push_back({{"id",entry.value("id",int64_t{})},{"title",text(entry,"trackName")},
            {"artist",text(entry,"artistName")},{"album",text(entry,"albumName")},{"duration",number(entry,"duration")},
            {"plain",plain},{"synced",synced}});
        if(result.size()>=25)break;
    }
    std::stable_sort(result.begin(),result.end(),[&](const Json& a,const Json& b){
        return std::abs(number(a,"duration")-duration)<std::abs(number(b,"duration")-duration);
    });
    return result;
}
std::string updateDownloader(std::stop_token stop) {
    auto release = Json::parse(
        httpsGet(L"https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest", 2 * 1024 * 1024, stop));
    std::string url, digest, tag = release.value("tag_name", std::string{});
    for (auto &a : release["assets"])
        if (a.value("name", std::string{}) == "yt-dlp.exe") {
            url = a.value("browser_download_url", std::string{});
            digest = a.value("digest", std::string{});
        }
    if (!digest.starts_with("sha256:") || digest.size() != 71 ||
        !url.starts_with("https://github.com/yt-dlp/yt-dlp/releases/download/"))
        throw std::runtime_error("更新ファイルの検証情報がありません。");
    digest.erase(0, 7);
    auto dir = dataDir() / L"engines";
    fs::create_directories(dir);
    auto staged = dir / L"yt-dlp.next.exe", target = dir / L"yt-dlp.exe",
         backup = dir / L"yt-dlp.previous.exe";
    struct Cleanup {
        fs::path path;
        ~Cleanup() {
            std::error_code ec;
            fs::remove(path, ec);
        }
    } cleanup{staged};
    atomicWrite(staged, httpsGet(wide(url), 64 * 1024 * 1024, stop));
    if (sha256(staged) != digest)
        throw std::runtime_error("更新ファイルのSHA-256が一致しません。");
    auto verify = runProcess(staged, {L"--ignore-config", L"--version"}, stop, std::chrono::seconds(15));
    if (verify.code || verify.output.find(tag) == std::string::npos)
        throw std::runtime_error("新しいエンジンを起動できません。");
    requireActive(stop);
    if (fs::exists(target) && !CopyFileW(target.c_str(), backup.c_str(), FALSE))
        throw std::runtime_error("旧エンジンを退避できません。");
    if (!MoveFileExW(staged.c_str(), target.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH))
        throw std::runtime_error("更新を確定できません。");
    try {
        atomicWrite(dir / L"yt-dlp.sha256", digest);
    } catch (...) {
        if (fs::exists(backup))
            MoveFileExW(backup.c_str(), target.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH);
        throw;
    }
    return tag;
}
} // namespace tk
