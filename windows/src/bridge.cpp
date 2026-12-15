// SPDX-License-Identifier: GPL-3.0-or-later
#include "audio.hpp"
#include "jobs.hpp"
#include "system.hpp"
#include <commctrl.h>
#include <random>

namespace tk {
namespace {
Json trackJson(const Track& t, bool detail = false) {
    Json result={{"id",t.id},{"path",t.path},{"title",t.title},{"artist",t.artist},{"album",t.album},
                 {"art",t.art},{"duration",t.duration},{"favorite",t.favorite},{"codec",t.codec},
                 {"rate",t.rate},{"channels",t.channels},{"plays",t.plays}};
    if (detail) result["lyrics"]=t.lyrics;
    return result;
}
class Engine {
    const fs::path root=dataDir();
    HWND hwnd;
    Handle profileLock;
    std::atomic<uint64_t> endedGeneration{0};
    std::atomic<uint64_t> jobsRevision{1};
    uint64_t acknowledgedJobs=0;
    std::mutex operationsMutex;
    std::map<std::string,std::stop_source> operations;
    std::set<std::string> cancelled;
    std::optional<Track> current, previewOriginal, studioSource;
    double resumePosition=0, studioOffset=0;
    bool resumePlaying=false;
    std::string studioPath;
    std::vector<int64_t> queue;
    int cursor=-1, following=-1, repeat=0;
    bool shuffle=false;
    uint64_t serial=0, plannedSerial=0;
    std::mt19937 random{std::random_device{}()};
    std::unique_ptr<SystemIntegration> system;
    Store store;
    Audio audio;
    Jobs jobs;

    static Handle lock(const fs::path& root) {
        auto name=L"Local\\ToneKeep.Instance."+std::to_wstring(std::hash<std::string>{}(pathKey(root)));
        Handle handle(CreateMutexW(nullptr,TRUE,name.c_str()));
        if (!handle || GetLastError()==ERROR_ALREADY_EXISTS)
            throw std::runtime_error("このライブラリを使用中のToneKeepを閉じてください。");
        return handle;
    }
    static LRESULT CALLBACK windowHook(HWND h,UINT message,WPARAM w,LPARAM l,UINT_PTR,DWORD_PTR data) {
        auto& self=*reinterpret_cast<Engine*>(data);
        try {
            if(message==WM_TRAY_EVENT && self.system){self.system->trayEvent(l);return 0;}
            if(message==WM_SYSTEM_ACTION) {
                switch((SystemAction)w) {
                case SystemAction::Play: if(!self.audio.snapshot().playing)self.toggle(); break;
                case SystemAction::Pause: self.audio.pause(); break;
                case SystemAction::Next: self.advance(1); break;
                case SystemAction::Previous: self.advance(-1); break;
                case SystemAction::Seek: self.audio.seek((double)l/1000); break;
                case SystemAction::Stop: self.audio.stop(); break;
                case SystemAction::Show: ShowWindow(h,SW_RESTORE);SetForegroundWindow(h);break;
                case SystemAction::Exit: PostMessageW(h,WM_CLOSE,0,0);break;
                }
                return 0;
            }
        } catch (...) {}
        return DefSubclassProc(h,message,w,l);
    }
    std::optional<Track> get(int64_t id) {return id>0?store.track(id):std::nullopt;}
    Track requireTrack(int64_t id) {
        auto track=get(id);
        if(!track) throw std::runtime_error("曲が見つかりません。");
        return *track;
    }
    void select(int index) {
        if(index<0 || (size_t)index>=queue.size())return;
        auto track=get(queue[(size_t)index]);
        if(!track)return;
        cursor=index;
        current=track;
        studioSource.reset();
        previewOriginal.reset();
        audio.play(*track);
        serial=audio.snapshot().trackSerial;
        plannedSerial=0;
        store.played(track->id);
    }
    int nextIndex() {
        if(queue.empty())return -1;
        if(repeat==2 && cursor>=0)return cursor;
        if(shuffle && queue.size()>1){
            std::uniform_int_distribution<int> choose(0,(int)queue.size()-2);
            int i=choose(random);return i>=cursor?i+1:i;
        }
        if(cursor+1<(int)queue.size())return cursor+1;
        return repeat==1?0:-1;
    }
    void advance(int direction) {
        if(studioSource){endStudio();return;}
        if(direction<0 && audio.snapshot().position>3){audio.seek(0);return;}
        int index=direction<0?cursor-1:(plannedSerial==serial?following:nextIndex());
        if(index<0 && direction<0 && repeat==1)index=(int)queue.size()-1;
        if(index>=0) select(index);
        else audio.pause();
    }
    void toggle() {
        if(audio.snapshot().track.path.empty()) {
            if(current)audio.play(*current);
            else if(!queue.empty())select(0);
        } else audio.toggle();
    }
    void remember() {
        auto snapshot=audio.snapshot();
        auto remembered=studioSource?previewOriginal:current;
        if(remembered && remembered->id>0) {
            store.setSetting("track",std::to_string(remembered->id));
            store.setSetting("position",std::to_string(studioSource?resumePosition:snapshot.position));
        }
        store.setSetting("queue",Json(queue).dump());
        store.setSetting("queue_cursor",std::to_string(cursor));
        store.setSetting("volume",std::to_string(audio.volume()));
        store.setSetting("shuffle",shuffle?"1":"0");
        store.setSetting("repeat",std::to_string(repeat));
    }
    void endStudio() {
        if(!studioSource)return;
        current=previewOriginal;
        studioSource.reset();
        previewOriginal.reset();
        if(current)audio.play(*current,resumePosition,!resumePlaying);
        else audio.stop();
        serial=audio.snapshot().trackSerial;
        plannedSerial=0;
    }
    Json state() {
        auto snapshot=audio.snapshot();
        if(endedGeneration.exchange(0)==snapshot.generation && snapshot.generation!=0) {
            if(studioSource)endStudio();
            else if(snapshot.track.path.empty())advance(1);
            snapshot=audio.snapshot();
        }
        if(snapshot.trackSerial!=serial) {
            if(!studioSource && snapshot.track.id>0 && !snapshot.track.path.empty()) {
                current=get(snapshot.track.id).value_or(snapshot.track);
                if(following>=0 && following<(int)queue.size() && queue[(size_t)following]==current->id)cursor=following;
                store.played(current->id);
            }
            serial=snapshot.trackSerial;
            plannedSerial=0;
        }
        if(current && !studioSource && plannedSerial!=serial) {
            plannedSerial=serial;
            following=nextIndex();
            audio.setNext(following<0?std::nullopt:get(queue[(size_t)following]),serial);
        }
        if(system){
            system->playback(snapshot,current?&*current:nullptr);
            auto revision=jobsRevision.load();
            if(revision!=acknowledgedJobs){system->jobs(store.jobs());acknowledgedJobs=revision;}
        }
        return {{"track",current?trackJson(*current):Json(nullptr)},{"position",snapshot.position},
            {"playing",snapshot.playing},{"loading",snapshot.loading},{"error",snapshot.error},
            {"volume",audio.volume()},{"shuffle",shuffle},{"repeat",repeat},{"serial",serial},
            {"jobsRevision",jobsRevision.load()},{"studio",studioSource.has_value()},
            {"studioPosition",studioSource?(studioPath==studioSource->path?snapshot.position:studioOffset+snapshot.position):0.}};
    }
    Json worker(const std::string& action,const Json& args,std::stop_token stop) {
        if(action=="search"){
            auto query=args.at("query").get<std::string>();
            bool sc=args.value("soundcloud",false);
            bool playlist=query.find("list=")!=std::string::npos || query.find("/sets/")!=std::string::npos;
            Json results=Json::array();
            for(const auto& r:search(query,sc,playlist,stop))
                results.push_back({{"title",r.title},{"artist",r.artist},{"url",r.url},{"duration",r.duration},
                                   {"site",r.site},{"thumbnail",r.thumbnail}});
            return results;
        }
        if(action=="update")return updateDownloader(stop);
        Track source=args.contains("id")&&args["id"].get<int64_t>()>0?requireTrack(args["id"].get<int64_t>()):probe(wide(args.at("path").get<std::string>()),stop);
        auto key=std::to_string(std::hash<std::string>{}(pathKey(wide(source.path))))+"-"+std::to_string(source.modified);
        if(action=="wave"){
            auto file=root/"waveforms"/(key+".json");
            Json peaks;
            if(fs::is_regular_file(file))peaks=Json::parse(readFile(file,65536),nullptr,false);
            if(!peaks.is_array()){peaks=waveform(source,stop);atomicWrite(file,peaks.dump());}
            return {{"track",trackJson(source,true)},{"peaks",peaks}};
        }
        double start=std::clamp(args.value("start",0.),0.,std::max(0.,source.duration-.1));
        Pitch p{args.value("key",0),args.value("formants",true),"wav"};
        auto cache=root/"previews"/(key+"-"+std::to_string(p.semitones)+"-"+(p.formants?"f":"n")+"-"+std::to_string((int64_t)(start*1000)));
        auto result=cache/"audio.wav";
        if(!fs::is_regular_file(result) || !fs::is_regular_file(cache/"ready")){
            auto work=root/"previews"/guid();
            struct Cleanup{fs::path dir;~Cleanup(){std::error_code ec;fs::remove_all(dir,ec);}} cleanup{work};
            auto output=renderPitch(wide(source.path),work,p,stop,[](double,std::string_view){},start);
            requireActive(stop);fs::create_directories(cache);
            if(!MoveFileExW(output.c_str(),result.c_str(),MOVEFILE_REPLACE_EXISTING|MOVEFILE_WRITE_THROUGH))throw std::runtime_error("試聴を保存できません。");
            atomicWrite(cache/"ready","1");
        }
        auto preview=probe(result,stop);
        return {{"path",preview.path},{"duration",preview.duration},{"start",start}};
    }

public:
    explicit Engine(HWND window):hwnd(window),profileLock(lock(root)),store(root/"library.db"),
        audio([this](bool ended,uint64_t generation){if(ended)endedGeneration=generation;}),
        jobs(store,[this]{++jobsRevision;}) {
        try{queue=Json::parse(store.setting("queue","[]")).get<std::vector<int64_t>>();}catch(...){}
        auto id=std::strtoll(store.setting("track","0").c_str(),nullptr,10);
        current=get(id);
        if(current && !fs::is_regular_file(wide(current->path)))current.reset();
        auto at=std::find(queue.begin(),queue.end(),id);
        cursor=at==queue.end()?-1:(int)(at-queue.begin());
        auto saved=std::atoi(store.setting("queue_cursor","-1").c_str());
        if(saved>=0 && saved<(int)queue.size() && queue[(size_t)saved]==id)cursor=saved;
        if(current){audio.play(*current,std::atof(store.setting("position","0").c_str()),true);serial=audio.snapshot().trackSerial;}
        audio.volume((float)std::atof(store.setting("volume","0.75").c_str()));
        shuffle=store.setting("shuffle","0")=="1";
        repeat=std::clamp(std::atoi(store.setting("repeat","0").c_str()),0,2);
        if(hwnd){system=std::make_unique<SystemIntegration>(hwnd);SetWindowSubclass(hwnd,windowHook,19,(DWORD_PTR)this);}
    }
    ~Engine(){if(hwnd)RemoveWindowSubclass(hwnd,windowHook,19);try{remember();}catch(...){}}
    Json call(const std::string& action,const Json& args) {
        if(action=="cancelOperation") {
            auto key=args.at("token").get<std::string>();std::lock_guard lock(operationsMutex);
            auto it=operations.find(key);if(it!=operations.end())it->second.request_stop();else{if(cancelled.size()>256)cancelled.clear();cancelled.insert(key);}
            return nullptr;
        }
        if(action=="wave" || action=="preview" || action=="search" || action=="update") {
            auto key=args.at("token").get<std::string>();std::stop_token token;
            {std::lock_guard lock(operationsMutex);if(cancelled.erase(key))throw std::runtime_error("中止しました。");token=operations.try_emplace(key).first->second.get_token();}
            auto cleanup=[&]{std::lock_guard lock(operationsMutex);operations.erase(key);};
            try{auto result=worker(action,args,token);requireActive(token);cleanup();return result;}catch(...){cleanup();throw;}
        }
        if(action=="state")return state();
        if(action=="tracks"){
            auto view=(LibraryView)std::clamp(args.value("view",4),0,6);
            Json result=Json::array();
            for(auto& t:store.tracks(view,args.value("query",std::string{}),args.value("sort",0),args.value("playlist",int64_t{})))
                result.push_back(trackJson(t));
            return result;
        }
        if(action=="track")return trackJson(requireTrack(args.at("id").get<int64_t>()),true);
        if(action=="range")return store.range(requireTrack(args.at("id").get<int64_t>()).id);
        if(action=="rangeSave")return store.saveRange(requireTrack(args.at("id").get<int64_t>()).id,args.at("range"));
        if(action=="rangeImport"){
            store.importRanges(Json::parse(readFile(wide(args.at("path").get<std::string>()),1024*1024)));
            return true;
        }
        if(action=="rangeEnqueue"){
            bool lookup=args.value("lookup",false),force=args.value("force",false),isolated=args.value("isolated",false);
            auto ids=args.value("ids",std::vector<int64_t>{});
            if(ids.empty())for(auto& track:store.tracks())ids.push_back(track.id);
            std::set<int64_t> seen;
            int count=0;
            for(auto id:ids) {
                auto [original,shift]=store.rangeOrigin(id);
                if(!seen.insert(original).second || (!force&&!store.range(original).is_null()))continue;
                auto track=requireTrack(original);
                store.enqueue("range",track.path,track.title,{{"track",original},{"lookup",lookup},{"force",force},{"isolated",isolated}});
                ++count;
            }
            ++jobsRevision;jobs.wake();
            return count;
        }
        if(action=="lyricDocument")return store.trackLyrics(requireTrack(args.at("id").get<int64_t>()));
        if(action=="lyricSave"){
            store.saveLyrics(requireTrack(args.at("id").get<int64_t>()).id,args.at("document"));
            return true;
        }
        if(action=="lyricsEnqueue"){
            auto track=requireTrack(args.at("id").get<int64_t>());
            auto query=args.at("query");
            query["duration"]=track.duration;
            if(query.value("track_name",std::string{}).empty())throw std::runtime_error("曲名を入力してください。");
            auto id=store.enqueue("lyrics-search",track.path,track.title,query);
            ++jobsRevision;jobs.wake();
            return id;
        }
        if(action=="lyricsResults"){
            auto file=root/L"lyrics-search"/(std::to_wstring(args.at("job").get<int64_t>())+L".json");
            if(!fs::is_regular_file(file))return Json::array();
            auto results=Json::parse(readFile(file,2*1024*1024));
            std::error_code ec;
            fs::remove(file,ec);
            return results;
        }
        if(action=="lyrics"){
            auto track=requireTrack(args.at("id").get<int64_t>());
            auto doc=store.trackLyrics(track);
            auto timed=doc.value("synced",std::string{});
            auto plain=doc.value("plain",std::string{});
            auto parsed=parseLrc(timed);
            Json lines=Json::array();
            bool plainMode=args.value("plain",false);
            const auto offset=doc.value("offsetMs",0)/1000.0;
            if(!parsed.empty() && (!plainMode || plain.empty()))
                for(auto& line:parsed)lines.push_back({{"seconds",plainMode?-1.:std::max(0.,line.seconds+offset)},{"text",line.text}});
            if(lines.empty()){
                std::istringstream stream(plain.empty()?timed:plain);std::string line;
                while(std::getline(stream,line))if(!line.empty())lines.push_back({{"seconds",-1},{"text",line}});
            }
            return lines;
        }
        if(action=="queue"){
            Json result=Json::array();
            for(size_t i=0;i<queue.size();++i)if(auto t=get(queue[i])){auto row=trackJson(*t);row["index"]=i;row["current"]=(int)i==cursor;result.push_back(row);}
            return result;
        }
        if(action=="playlists")return store.playlists();
        if(action=="jobs"){
            Json result=Json::array();
            for(auto& j:store.jobs())result.push_back({{"id",j.id},{"kind",j.kind},{"input",j.input},{"title",j.title},{"state",j.state},{"progress",j.progress},{"message",j.message},{"output",j.output}});
            return result;
        }
        if(action=="settingValue"){
            auto key=args.at("key").get<std::string>();
            if(key=="my-range"||key=="show-range"||key=="lyric-font")return store.setting(key);
        }
        if(action=="settings")return {{"theme",store.setting("theme","system")},{"destination",store.setting("destination",utf8((root/"Music").wstring()))},{"root",utf8(root.wstring())},{"screen",store.setting("winui-screen","Home")},{"format",store.setting("format","0")}};
        if(action=="setting"){
            auto key=args.at("key").get<std::string>();
            if(key=="theme"||key=="destination"||key=="winui-screen"||key=="format"||key=="my-range"||key=="show-range"||key=="lyric-font")store.setSetting(key,args.at("value").get<std::string>());
        } else if(action=="play"){
            auto id=args.at("id").get<int64_t>();
            if(args.contains("queue"))queue=args["queue"].get<std::vector<int64_t>>();
            auto at=std::find(queue.begin(),queue.end(),id);
            if(at==queue.end()){queue.push_back(id);select((int)queue.size()-1);}
            else select((int)(at-queue.begin()));
        } else if(action=="queuePlay")select(args.at("index").get<int>());
        else if(action=="toggle")toggle();
        else if(action=="pause")audio.pause();
        else if(action=="next")advance(args.value("direction",1));
        else if(action=="seek")audio.seek(args.at("position").get<double>());
        else if(action=="volume")audio.volume(args.at("value").get<float>());
        else if(action=="shuffle"){shuffle=!shuffle;plannedSerial=0;}
        else if(action=="repeat"){repeat=(repeat+1)%3;plannedSerial=0;}
        else if(action=="remember")remember();
        else if(action=="studioEnd")endStudio();
        else if(action=="studioPlay"){
            auto original=args.at("source").get<std::string>();
            auto saved=get(args.value("id",int64_t{}));
            auto source=saved&&saved->path==original?*saved:probe(wide(original));
            source.id=0; // A preview has its own timeline and is never an editable library track.
            if(!studioSource){auto snap=audio.snapshot();previewOriginal=current;resumePlaying=snap.playing;resumePosition=snap.position;}
            studioSource=source;
            studioPath=args.at("path").get<std::string>();
            studioOffset=args.value("start",0.);
            auto display=source;display.path=studioPath;display.duration=args.value("duration",source.duration);
            current=display;
            audio.play(display,args.value("position",0.));serial=audio.snapshot().trackSerial;audio.setNext({},serial);
        } else if(action=="queueNext"){
            auto at=std::clamp(cursor+1,0,(int)queue.size());
            queue.insert(queue.begin()+at,args.at("id").get<int64_t>());plannedSerial=0;
        } else if(action=="queueReorder"){
            const auto order=args.at("order").get<std::vector<int>>();
            const auto ids=args.at("ids").get<std::vector<int64_t>>();
            auto slots=order;
            std::sort(slots.begin(),slots.end());
            if(order.size()!=ids.size() || std::adjacent_find(slots.begin(),slots.end())!=slots.end())
                throw std::runtime_error("キューの並び順が正しくありません。");
            for(size_t i=0;i<order.size();++i)
                if(order[i]<0 || (size_t)order[i]>=queue.size() || queue[(size_t)order[i]]!=ids[i])
                    throw std::runtime_error("キューが更新されました。もう一度お試しください。");
            auto moved=queue;
            int movedCursor=cursor, movedFollowing=following;
            for(size_t i=0;i<order.size();++i){
                moved[(size_t)slots[i]]=ids[i];
                if(order[i]==cursor)movedCursor=slots[i];
                if(order[i]==following)movedFollowing=slots[i];
            }
            cursor=movedCursor;
            following=movedFollowing;
            queue.swap(moved);
            plannedSerial=0;
        } else if(action=="queueEdit"){
            int index=args.at("index").get<int>(),direction=args.value("direction",0),to=index+direction;
            if(index>=0&&index<(int)queue.size()){
                if(!direction){queue.erase(queue.begin()+index);if(index<=cursor)--cursor;}
                else if(to>=0&&to<(int)queue.size()){std::swap(queue[(size_t)index],queue[(size_t)to]);if(cursor==index)cursor=to;else if(cursor==to)cursor=index;}
                plannedSerial=0;
            }
        } else if(action=="favorite") {
            auto t=requireTrack(args.at("id").get<int64_t>());store.favorite(t.id,!t.favorite);if(current&&current->id==t.id)current->favorite=!t.favorite;
        } else if(action=="edit"){
            auto t=requireTrack(args.at("id").get<int64_t>());
            t.title=args.value("title",t.title);t.artist=args.value("artist",t.artist);t.album=args.value("album",t.album);
            if(args.contains("lyricsPath")){t.lyrics=readFile(wide(args["lyricsPath"].get<std::string>()),1024*1024);wide(t.lyrics);}
            if(args.contains("artPath")){
                auto original=fs::path(wide(args["artPath"].get<std::string>()));
                auto destination=root/"artwork"/(wide(guid())+original.extension().wstring());
                fs::create_directories(destination.parent_path());fs::copy_file(original,destination);
                t.art=utf8(destination.wstring());
            }
            store.edit(t);
            if(current&&current->id==t.id)current=t;
        } else if(action=="remove")store.remove(args.at("id").get<int64_t>());
        else if(action=="playlistNew")return store.createPlaylist(args.at("name").get<std::string>());
        else if(action=="playlistAdd")store.addToPlaylist(args.at("playlist").get<int64_t>(),args.at("id").get<int64_t>());
        else if(action=="playlistRemove")store.removeFromPlaylist(args.at("playlist").get<int64_t>(),args.at("id").get<int64_t>());
        else if(action=="playlistImport" || action=="playlistExport"){
            fs::path path=wide(args.at("path").get<std::string>());
            auto id=args.value("playlist",int64_t{});
            if(action=="playlistImport"){if(!id)id=store.createPlaylist(utf8(path.stem().wstring()));store.importM3u(path,id);}
            else store.exportM3u(path,id);
            return id;
        } else if(action=="import"||action=="rescan"){
            std::vector<fs::path> paths;
            if(action=="rescan")paths=store.folders();else for(auto& path:args.at("paths"))paths.emplace_back(wide(path.get<std::string>()));
            for(auto& path:paths){if(fs::is_directory(path))store.addFolder(path);store.enqueue("import",utf8(path.wstring()),utf8(path.filename().wstring()));}
            jobs.wake();
        } else if(action=="download"){
            auto group=guid();
            for(auto& item:args.at("items"))store.enqueue("download",validateUrl(item.at("url").get<std::string>()),item.at("title").get<std::string>(),Json::object(),group);
            jobs.wake();
        } else if(action=="pitch"){
            auto path=args.at("path").get<std::string>();auto title=args.at("title").get<std::string>();auto options=args.at("options");
            store.enqueue("pitch",path,title,options);jobs.wake();
        } else if(action=="retry"){store.retry(args.at("id").get<int64_t>());jobs.wake();}
        else if(action=="cancel")jobs.cancel(args.at("id").get<int64_t>());
        else if(action=="cancelAll")jobs.cancelAll();
        else if(action=="moveJob")store.moveJob(args.at("id").get<int64_t>(),args.at("direction").get<int>());
        else throw std::runtime_error("Unknown engine action");
        ++jobsRevision;
        return nullptr;
    }
};
char* response(Json value) {
    auto string=value.dump(-1,' ',false,Json::error_handler_t::replace);
    auto buffer=static_cast<char*>(CoTaskMemAlloc(string.size()+1));
    if(buffer)memcpy(buffer,string.c_str(),string.size()+1);
    return buffer;
}
}
}

extern "C" {
__declspec(dllexport) void* tk_create(HWND hwnd,char** error) noexcept {
    *error=nullptr;
    try{return new tk::Engine(hwnd);}catch(const std::exception& e){*error=tk::response({{"error",e.what()}});}
    catch(...){*error=tk::response({{"error","ToneKeepを起動できません。"}});}
    return nullptr;
}
__declspec(dllexport) char* tk_call(void* handle,const char* method,const char* arguments) noexcept {
    try{return tk::response({{"result",static_cast<tk::Engine*>(handle)->call(method,tk::Json::parse(arguments))}});}
    catch(const std::exception& e){return tk::response({{"error",e.what()}});}
    catch(...){return tk::response({{"error","処理に失敗しました。"}});}
}
__declspec(dllexport) void tk_free(void* memory) noexcept {CoTaskMemFree(memory);}
__declspec(dllexport) void tk_destroy(void* handle) noexcept {delete static_cast<tk::Engine*>(handle);}
}
