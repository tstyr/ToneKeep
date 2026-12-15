#include "jobs.hpp"
#include "../../shared/range.hpp"
#include <set>
#include <fstream>
namespace tk {
Jobs::Jobs(Store &store, std::function<void()> changed) : store_(store), changed_(std::move(changed)) {
    store_.recover();
    worker_ = std::jthread([this](std::stop_token s) { loop(s, 2); });
    downloadOne_ = std::jthread([this](std::stop_token s) { loop(s, 1); });
    downloadTwo_ = std::jthread([this](std::stop_token s) { loop(s, 1); });
    watcher_ = std::jthread([this](std::stop_token s) { watch(s); });
}
Jobs::~Jobs() {
    watcher_.request_stop();
    worker_.request_stop();
    downloadOne_.request_stop();
    downloadTwo_.request_stop();
    {
        std::lock_guard lock(mutex_);
        for (auto &[id, source] : activeStops_)
            source.request_stop();
    }
    wake_.notify_all();
}
void Jobs::wake() {
    ++revision_;
    wake_.notify_all();
}
void Jobs::cancel(int64_t id) {
    store_.cancel(id);
    {
        std::lock_guard lock(mutex_);
        if (auto it = activeStops_.find(id); it != activeStops_.end())
            it->second.request_stop();
    }
    changed_();
    wake();
}
void Jobs::cancelAll() {
    store_.cancelAll();
    {
        std::lock_guard lock(mutex_);
        for (auto &[id, source] : activeStops_)
            source.request_stop();
    }
    changed_();
    wake();
}
void Jobs::loop(std::stop_token stop, int lane) {
    ComApartment apartment;
    // Completed outputs are imported again after a crash between publish and library registration.
    if (lane == 2)
        for (auto &j : store_.jobs())
            if (j.state == "complete" && !j.output.empty() && !store_.trackByPath(wide(j.output)))
                try {
                    importFile(wide(j.output), stop);
                } catch (...) {
                }
    while (!stop.stop_requested()) {
        try {
            auto revision = revision_.load();
            auto job = store_.claim(lane);
            if (!job) {
                std::unique_lock lock(mutex_);
                wake_.wait_for(lock, stop, std::chrono::seconds(2),
                               [&] { return revision_.load() != revision; });
                continue;
            }
            std::stop_token token;
            {
                std::lock_guard lock(mutex_);
                auto &source = activeStops_[job->id];
                source = std::stop_source{};
                token = source.get_token();
                if (stop.stop_requested())
                    source.request_stop();
            }
            changed_();
            try {
                if (store_.active(*job))
                    execute(*job, token);
            } catch (const std::exception &e) {
                store_.finish(*job, token.stop_requested() ? "cancelled" : "failed", e.what());
            }
            {
                std::lock_guard lock(mutex_);
                activeStops_.erase(job->id);
            }
            changed_();
        } catch (const std::exception &) {
            std::unique_lock lock(mutex_);
            wake_.wait_for(lock, stop, std::chrono::seconds(2), [] { return false; });
        }
    }
}
void Jobs::importFile(const fs::path &path, std::stop_token stop) {
    requireActive(stop);
    if (!audioFile(path) || !fs::is_regular_file(path))
        return;
    auto existing = store_.trackByPath(path);
    if (existing && existing->modified == fs::last_write_time(path).time_since_epoch().count() &&
        existing->bytes == (int64_t)fs::file_size(path))
        return;
    auto t = probe(path, stop);
    extractArtwork(t, dataDir() / L"artwork", stop);
    requireActive(stop);
    store_.upsert(t);
}
void Jobs::execute(const Job &j, std::stop_token stop) {
    if (j.kind == "import") {
        fs::path path(wide(j.input));
        int64_t imported = 0, failed = 0;
        if (fs::is_directory(path)) {
            std::error_code ec;
            fs::recursive_directory_iterator it(path, fs::directory_options::skip_permission_denied, ec), end;
            for (; it != end; it.increment(ec)) {
                requireActive(stop);
                if (ec) {
                    ec.clear();
                    continue;
                }
                if (it->is_symlink(ec)) {
                    if (it->is_directory(ec))
                        it.disable_recursion_pending();
                    continue;
                }
                if (it->is_directory(ec) && it->path().filename().wstring().starts_with(L".tonekeep-work-")) {
                    it.disable_recursion_pending();
                    continue;
                }
                if (!it->is_regular_file(ec) || !audioFile(it->path()))
                    continue;
                try {
                    importFile(it->path(), stop);
                    ++imported;
                } catch (...) {
                    requireActive(stop);
                    ++failed;
                }
                if ((imported + failed) % 10 == 0) {
                    store_.progress(j, -1, "登録 " + std::to_string(imported) + "曲");
                    changed_();
                }
            }
        } else {
            importFile(path, stop);
            imported = 1;
        }
        store_.finish(j, "complete",
                      std::to_string(imported) + "曲を登録" +
                          (failed ? "・読み込み不可 " + std::to_string(failed) + "曲" : ""));
        return;
    }
    if(j.kind=="lyrics-search"){
        auto results=searchLyrics(j.options,stop);
        if(!store_.active(j))return;
        auto cache=dataDir()/L"lyrics-search";
        fs::create_directories(cache);
        for(const auto& previous:fs::directory_iterator(cache)) {
            std::error_code ec;
            auto date=previous.last_write_time(ec);
            if(!ec && previous.path().extension()==L".json" && fs::file_time_type::clock::now()-date>std::chrono::hours(24))
                fs::remove(previous.path(),ec);
        }
        atomicWrite(cache/(std::to_wstring(j.id)+L".json"),results.dump());
        store_.finish(j,"complete",results.empty()?"候補がありません":std::to_string(results.size())+" 件の候補");
        return;
    }
    if (j.kind == "range") {
        auto track=store_.track(j.options.at("track").get<int64_t>());
        if(!track || track->path!=j.input)throw std::runtime_error("解析する音源が見つかりません。");
        auto source=fs::path(wide(j.input));
        auto sameFile=[&] {return fs::file_size(source)==(uintmax_t)track->bytes &&
            fs::last_write_time(source).time_since_epoch().count()==track->modified;};
        if(!sameFile())throw std::runtime_error("音源が変更されました。登録し直してください。");
        auto active=[&]{return !stop.stop_requested() && store_.active(j);};
        store_.progress(j,-1,"キャッシュを確認中");changed_();
        auto hash=sha256(source);
        auto cached=store_.rangeByHash(hash);
        bool isolated=j.options.value("isolated",false);
        if(!j.options.value("force",false) && !cached.is_null() &&
           (isolated || cached.value("source","")!="local-vocal")) {
            if(store_.saveRange(track->id,cached,&j,&*track))store_.finish(j,"complete","キャッシュを使用");
            return;
        }
        if(!j.options.value("force",false)) {
            auto shared=store_.sharedRange(hash);
            if(!shared.is_null()){
                if(store_.saveRange(track->id,shared,&j,&*track))store_.finish(j,"complete","共通音域データを使用");
                return;
            }
        }
        if(j.options.value("lookup",false))throw std::runtime_error("一致する音域データがありません。音源解析か手動入力を選んでください。");
        if(!active())return;
        if(track->duration>1800)throw std::runtime_error("30分以下の音源を選んでください。");
        auto work=dataDir()/L"range-work";
        fs::create_directories(work);
        auto pcm=work/(wide(j.token)+L".pcm");
        struct RemoveFile { fs::path path; ~RemoveFile(){std::error_code ec;fs::remove(path,ec);} } cleanup{pcm};
        store_.progress(j,-1,"音声を読み込み中");changed_();
        auto result=runProcess(tool(L"ffmpeg.exe"),{L"-nostdin",L"-v",L"error",L"-protocol_whitelist",L"file,pipe",
            L"-threads",L"1",L"-i",source.wstring(),L"-map",L"0:a:0",L"-vn",L"-t",L"1801",L"-ar",L"8000",L"-ac",L"2",
            L"-f",L"s16le",pcm.wstring()},stop,std::chrono::minutes(5));
        if(result.code || !fs::is_regular_file(pcm) || fs::file_size(pcm)>1800ULL*32000)
            throw std::runtime_error("解析用の音声を準備できません。");
        std::ifstream input(pcm,std::ios::binary);
        double frames=fs::file_size(pcm)/800.0;
        auto range=tonekeep::detectRange(input,isolated,[&](int frame){
            if((frame-1)%80==0){store_.progress(j,std::min(.99,frame/frames),"安定した音程を集計中");changed_();}
            return active();
        });
        Json data={{"schema",1},{"low",range.low},{"high",range.high},{"mainLow",range.mainLow},
            {"mainHigh",range.mainHigh},{"source",isolated?"local-vocal":"local-mix"},{"confidence",range.confidence},
            {"algorithm",tonekeep::rangeAlgorithm},{"audioHash",hash},{"histogramMs",range.milliseconds},
            {"analyzedAt",std::time(nullptr)}};
        if(!sameFile())throw std::runtime_error("解析中に音源が変更されました。");
        if(store_.saveRange(track->id,data,&j,&*track))store_.finish(j,"complete","音域の推定を保存しました");
        return;
    }
    auto outputDir = fs::path(wide(j.options.value(
        "destination", store_.setting("destination", utf8((dataDir() / L"Music").wstring())))));
    fs::create_directories(outputDir);
    auto space = fs::space(outputDir);
    if (space.available < 64 * 1024 * 1024)
        throw std::runtime_error("保存先の空き容量が不足しています。");
    auto work = outputDir / (L".tonekeep-work-" + wide(j.token));
    fs::create_directory(work);
    struct Cleanup {
        fs::path path;
        ~Cleanup() {
            std::error_code ec;
            fs::remove_all(path, ec);
        }
    } cleanup{work};
    fs::path staged;
    if (j.kind == "pitch") {
        Pitch p{j.options.value("semitones", 0), j.options.value("formants", true),
                j.options.value("format", std::string("flac"))};
        staged = renderPitch(wide(j.input), work, p, stop, [&](double v, std::string_view message) {
            requireActive(stop);
            if (!store_.active(j))
                throw std::runtime_error("中止しました。");
            store_.progress(j, v, message);
            changed_();
        });
    } else if (j.kind == "download") {
        auto a = ytdlpBase();
        a.insert(a.end(), {L"--no-playlist",
                           L"--newline",
                           L"--progress",
                           L"--progress-delta",
                           L"0.4",
                           L"--progress-template",
                           L"download:TKPROGRESS:%(progress.downloaded_bytes)s:%(progress.total_bytes,"
                           L"progress.total_bytes_estimate)s:%(progress.speed)s:%(progress.eta)s",
                           L"--no-mtime",
                           L"--no-overwrites",
                           L"--write-info-json",
                           L"--write-thumbnail",
                           L"--match-filters",
                           L"!is_live",
                           L"-f",
                           L"bestaudio/best",
                           L"--extract-audio",
                           L"--audio-format",
                           L"best",
                           L"-o",
                           (work / L"audio.%(ext)s").wstring(),
                           L"--",
                           wide(validateUrl(j.input))});
        auto r = runProcess(
            tool(L"yt-dlp.exe"), a, stop, std::chrono::hours(6),
            [&](std::string_view line) {
                if (!line.starts_with("TKPROGRESS:"))
                    return;
                double downloaded = 0, total = 0, speed = 0, eta = 0;
                std::string s(line.substr(11));
                std::replace(s.begin(), s.end(), ':', ' ');
                std::istringstream values(s);
                values >> downloaded >> total >> speed >> eta;
                std::string message = "保存中";
                if (speed > 0)
                    message += "・" + std::to_string((int)(speed / 1024)) + " KB/s";
                if (eta > 0)
                    message += "・残り " + std::to_string((int)eta) + "秒";
                store_.progress(j, total > 0 ? std::min(.999, downloaded / total) : -1, message);
                changed_();
            },
            work);
        if (r.code)
            throw std::runtime_error("音源を保存できません（yt-dlp " + std::to_string(r.code) +
                                     "）。通信状態とURLを確認して再試行してください。");
        for (auto &item : fs::directory_iterator(work))
            if (item.is_regular_file() && item.path().stem() == L"audio" && audioFile(item.path())) {
                if (!staged.empty())
                    throw std::runtime_error("保存ファイルを特定できません。");
                staged = item.path();
            }
    } else
        throw std::runtime_error("未対応の処理です。");
    requireActive(stop);
    if (staged.empty())
        throw std::runtime_error("出力された音源がありません。");
    auto info = probe(staged, stop);
    auto filename = wide(safeName(j.title) + "-" + std::to_string(j.id)) + staged.extension().wstring();
    auto destination = outputDir / filename;
    // If a previous attempt committed its file but was externally removed from the queue, preserve it too.
    if (fs::exists(destination))
        destination = outputDir / (destination.stem().wstring() + L"-" + wide(guid().substr(0, 8)) +
                                   destination.extension().wstring());
    if (!store_.publish(j, staged, destination))
        return;
    info.path = utf8(destination.wstring());
    info.modified = fs::last_write_time(destination).time_since_epoch().count();
    if (j.kind == "download") {
        auto json = work / L"audio.info.json";
        if (fs::is_regular_file(json))
            try {
                auto source = Json::parse(readFile(json));
                auto get = [&](const char *key, std::string fallback) {
                    auto i = source.find(key);
                    return i != source.end() && i->is_string() ? i->get<std::string>() : fallback;
                };
                info.title = get("track", get("title", j.title));
                info.artist = get("artist", get("uploader", info.artist));
                info.album = get("album", info.album);
            } catch (...) {
            }
        for (auto ext : {L".jpg", L".png", L".webp"}) {
            auto thumb = work / (L"audio" + std::wstring(ext));
            if (fs::is_regular_file(thumb)) {
                auto cached = dataDir() / L"artwork" / (wide(j.token) + ext);
                fs::create_directories(cached.parent_path());
                std::error_code ec;
                fs::copy_file(thumb, cached, fs::copy_options::skip_existing, ec);
                if (!ec)
                    info.art = utf8(cached.wstring());
                break;
            }
        }
    } else {
        if (auto original = store_.trackByPath(wide(j.input))) {
            info.title = j.title;
            info.artist = original->artist;
            info.album = original->album;
            info.art = original->art;
        }
    }
    // Once committed, cancellation cannot remove the user's completed file.
    auto child=store_.upsert(info);
    if(j.kind=="pitch")
        if(auto parent=store_.trackByPath(wide(j.input)))store_.linkPitch(*parent,info,child,j.options.value("semitones",0));
}
void Jobs::watch(std::stop_token stop) {
    std::vector<fs::path> paths;
    std::vector<HANDLE> notifications;
    auto close = [&] {
        for (auto h : notifications)
            if (h != INVALID_HANDLE_VALUE)
                FindCloseChangeNotification(h);
        notifications.clear();
    };
    while (!stop.stop_requested()) {
        try {
            auto current = store_.folders();
            if (current != paths) {
                close();
                paths = current;
                for (auto &p : paths)
                    notifications.push_back(FindFirstChangeNotificationW(
                        p.c_str(), TRUE,
                        FILE_NOTIFY_CHANGE_FILE_NAME | FILE_NOTIFY_CHANGE_DIR_NAME | FILE_NOTIFY_CHANGE_SIZE |
                            FILE_NOTIFY_CHANGE_LAST_WRITE));
            }
            for (size_t i = 0; i < notifications.size(); ++i)
                if (notifications[i] != INVALID_HANDLE_VALUE &&
                    WaitForSingleObject(notifications[i], 0) == WAIT_OBJECT_0) {
                    FindNextChangeNotification(notifications[i]);
                    auto p = utf8(paths[i].wstring());
                    store_.enqueue("import", p, utf8(paths[i].filename().wstring()));
                    wake();
                }
        } catch (...) {
        }
        std::unique_lock lock(mutex_);
        wake_.wait_for(lock, stop, std::chrono::seconds(3), [] { return false; });
    }
    close();
}
} // namespace tk
