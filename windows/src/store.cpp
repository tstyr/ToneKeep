#include "store.hpp"
#include <sstream>
namespace tk {
namespace {
class Statement {
    sqlite3_stmt *value_{};

  public:
    Statement(sqlite3 *db, std::string_view sql) {
        if (sqlite3_prepare_v2(db, sql.data(), (int)sql.size(), &value_, nullptr) != SQLITE_OK)
            throw std::runtime_error(sqlite3_errmsg(db));
    }
    ~Statement() {
        sqlite3_finalize(value_);
    }
    Statement &bind(int index, std::string_view value) {
        if (sqlite3_bind_text(value_, index, value.empty() ? "" : value.data(), (int)value.size(),
                              SQLITE_TRANSIENT) != SQLITE_OK)
            throw std::runtime_error("SQL binding failed");
        return *this;
    }
    Statement &bind(int index, int64_t value) {
        sqlite3_bind_int64(value_, index, value);
        return *this;
    }
    Statement &bind(int index, double value) {
        sqlite3_bind_double(value_, index, value);
        return *this;
    }
    bool row() {
        int code = sqlite3_step(value_);
        if (code == SQLITE_ROW)
            return true;
        if (code != SQLITE_DONE)
            throw std::runtime_error(sqlite3_errmsg(sqlite3_db_handle(value_)));
        return false;
    }
    std::string text(int index) {
        auto s = sqlite3_column_text(value_, index);
        return s ? (const char *)s : "";
    }
    int64_t integer(int index) {
        return sqlite3_column_int64(value_, index);
    }
    double number(int index) {
        return sqlite3_column_double(value_, index);
    }
};
Track getTrack(Statement &s) {
    Track t;
    t.id = s.integer(0);
    t.path = s.text(1);
    t.title = s.text(2);
    t.artist = s.text(3);
    t.album = s.text(4);
    t.duration = s.number(5);
    t.rate = (int)s.integer(6);
    t.channels = (int)s.integer(7);
    t.codec = s.text(8);
    t.bytes = s.integer(9);
    t.modified = s.integer(10);
    t.added = s.integer(11);
    t.lastPlayed = s.integer(12);
    t.plays = s.integer(13);
    t.favorite = s.integer(14) != 0;
    t.art = s.text(15);
    t.lyrics = s.text(16);
    t.present = s.integer(17) != 0;
    return t;
}
Job getJob(Statement &s) {
    Job j;
    j.id = s.integer(0);
    j.kind = s.text(1);
    j.input = s.text(2);
    j.title = s.text(3);
    j.state = s.text(4);
    j.message = s.text(5);
    j.progress = s.number(6);
    j.output = s.text(7);
    j.options = Json::parse(s.text(8));
    j.token = s.text(9);
    j.group = s.text(10);
    return j;
}
constexpr auto trackColumns =
    "t.id,t.path,t.title,t.artist,t.album,t.duration,t.rate,t.channels,t.codec,t.bytes,t.modified,t.added,t."
    "last_played,t.plays,t.favorite,t.art,t.lyrics,t.present";
constexpr auto jobColumns = "id,kind,input,title,state,message,progress,output,options,token,group_name";
std::string escapeLike(std::string_view q) {
    std::string r = "%";
    for (char c : q) {
        if (c == '%' || c == '_' || c == '!')
            r += '!';
        r += c;
    }
    return r + '%';
}
} // namespace
Store::Store(const fs::path &path) {
    fs::create_directories(path.parent_path());
    auto name = utf8(path.wstring());
    if (sqlite3_open_v2(name.c_str(), &db_,
                        SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX,
                        nullptr) != SQLITE_OK) {
        std::string error = db_ ? sqlite3_errmsg(db_) : "SQLite allocation failed";
        sqlite3_close(db_);
        db_ = nullptr;
        throw std::runtime_error(error);
    }
    sqlite3_busy_timeout(db_, 5000);
    try {
        exec("PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON; PRAGMA synchronous=FULL;");
        Statement version(db_, "PRAGMA user_version");
        version.row();
        auto v = version.integer(0);
        if (v > 2)
            throw std::runtime_error("このライブラリには新しいToneKeepが必要です。");
        if (v == 0) {
            exec(R"SQL(BEGIN IMMEDIATE;
CREATE TABLE tracks(id INTEGER PRIMARY KEY,path TEXT NOT NULL,path_key TEXT UNIQUE NOT NULL,title TEXT NOT NULL,artist TEXT NOT NULL DEFAULT '',album TEXT NOT NULL DEFAULT '',duration REAL NOT NULL DEFAULT 0,rate INTEGER NOT NULL DEFAULT 0,channels INTEGER NOT NULL DEFAULT 0,codec TEXT NOT NULL DEFAULT '',bytes INTEGER NOT NULL DEFAULT 0,modified INTEGER NOT NULL DEFAULT 0,added INTEGER NOT NULL,last_played INTEGER NOT NULL DEFAULT 0,plays INTEGER NOT NULL DEFAULT 0,favorite INTEGER NOT NULL DEFAULT 0,art TEXT NOT NULL DEFAULT '',lyrics TEXT NOT NULL DEFAULT '',present INTEGER NOT NULL DEFAULT 1);
CREATE INDEX tracks_album ON tracks(album,artist,title); CREATE INDEX tracks_artist ON tracks(artist,album,title); CREATE INDEX tracks_added ON tracks(added DESC,id DESC); CREATE INDEX tracks_played ON tracks(last_played DESC); CREATE INDEX tracks_favorite ON tracks(favorite,title);
CREATE TABLE playlists(id INTEGER PRIMARY KEY,name TEXT NOT NULL);
CREATE TABLE playlist_tracks(playlist INTEGER REFERENCES playlists(id) ON DELETE CASCADE,track INTEGER REFERENCES tracks(id) ON DELETE CASCADE,position INTEGER NOT NULL,PRIMARY KEY(playlist,track));
CREATE TABLE folders(path_key TEXT PRIMARY KEY,path TEXT NOT NULL);
CREATE TABLE settings(key TEXT PRIMARY KEY,value TEXT NOT NULL);
CREATE TABLE jobs(id INTEGER PRIMARY KEY,kind TEXT NOT NULL,input TEXT NOT NULL,title TEXT NOT NULL,state TEXT NOT NULL DEFAULT 'queued',message TEXT NOT NULL DEFAULT '',progress REAL NOT NULL DEFAULT -1,output TEXT NOT NULL DEFAULT '',options TEXT NOT NULL,token TEXT NOT NULL DEFAULT '',group_name TEXT NOT NULL DEFAULT '',dedupe TEXT NOT NULL,position INTEGER NOT NULL);
CREATE INDEX jobs_state ON jobs(state,position,id);
CREATE UNIQUE INDEX jobs_active_unique ON jobs(dedupe) WHERE state IN ('queued','running','publishing');
PRAGMA user_version=1; COMMIT;)SQL");
        }
        if (v < 2)
            exec("BEGIN IMMEDIATE; ALTER TABLE jobs ADD COLUMN publication_sha256 TEXT NOT NULL DEFAULT ''; "
                 "PRAGMA user_version=2; COMMIT;");
    } catch (...) {
        sqlite3_close(db_);
        db_ = nullptr;
        throw;
    }
}
Store::~Store() {
    if (db_)
        sqlite3_close(db_);
}
void Store::exec(std::string_view sql) {
    std::lock_guard lock(mutex_);
    char *error = nullptr;
    if (sqlite3_exec(db_, std::string(sql).c_str(), nullptr, nullptr, &error) != SQLITE_OK) {
        std::string message = error ? error : "SQLite failed";
        sqlite3_free(error);
        throw std::runtime_error(message);
    }
}
int64_t Store::upsert(const Track &t) {
    std::lock_guard lock(mutex_);
    Statement s(
        db_,
        R"SQL(INSERT INTO tracks(path,path_key,title,artist,album,duration,rate,channels,codec,bytes,modified,added,art,lyrics,present) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,1) ON CONFLICT(path_key) DO UPDATE SET path=excluded.path,duration=excluded.duration,rate=excluded.rate,channels=excluded.channels,codec=excluded.codec,bytes=excluded.bytes,modified=excluded.modified,present=1 RETURNING id)SQL");
    s.bind(1, t.path)
        .bind(2, pathKey(wide(t.path)))
        .bind(3, t.title)
        .bind(4, t.artist)
        .bind(5, t.album)
        .bind(6, t.duration)
        .bind(7, (int64_t)t.rate)
        .bind(8, (int64_t)t.channels)
        .bind(9, t.codec)
        .bind(10, t.bytes)
        .bind(11, t.modified)
        .bind(12, t.added ? t.added : unixTime())
        .bind(13, t.art)
        .bind(14, t.lyrics);
    s.row();
    return s.integer(0);
}
std::optional<Track> Store::track(int64_t id) {
    std::lock_guard lock(mutex_);
    Statement s(db_, std::string("SELECT ") + trackColumns + " FROM tracks t WHERE id=?");
    s.bind(1, id);
    if (s.row())
        return getTrack(s);
    return {};
}
std::optional<Track> Store::trackByPath(const fs::path &p) {
    std::lock_guard lock(mutex_);
    Statement s(db_, std::string("SELECT ") + trackColumns + " FROM tracks t WHERE path_key=?");
    s.bind(1, pathKey(p));
    if (s.row())
        return getTrack(s);
    return {};
}
std::vector<Track> Store::tracks(LibraryView view, std::string_view query, int sort, int64_t playlist) {
    std::lock_guard lock(mutex_);
    std::string sql = std::string("SELECT ") + trackColumns + " FROM tracks t ";
    if (view == LibraryView::Playlist)
        sql += " JOIN playlist_tracks p ON p.track=t.id AND p.playlist=? ";
    sql += " WHERE 1=1 ";
    if (view == LibraryView::Favorites)
        sql += " AND favorite=1 ";
    if (view == LibraryView::RecentPlayed)
        sql += " AND last_played>0 ";
    if (!query.empty())
        sql += " AND (title LIKE ? ESCAPE '!' OR artist LIKE ? ESCAPE '!' OR album LIKE ? ESCAPE '!') ";
    sql += " ORDER BY ";
    if (sort == 1)
        sql += "t.artist COLLATE NOCASE,t.album COLLATE NOCASE,t.title COLLATE NOCASE";
    else if (sort == 2)
        sql += "t.album COLLATE NOCASE,t.artist COLLATE NOCASE,t.title COLLATE NOCASE";
    else if (sort == 3)
        sql += "t.duration DESC,t.title COLLATE NOCASE";
    else if (sort == 4)
        sql += "t.plays DESC,t.title COLLATE NOCASE";
    else if (view == LibraryView::RecentAdded)
        sql += "t.added DESC,t.id DESC";
    else if (view == LibraryView::RecentPlayed)
        sql += "t.last_played DESC,t.id DESC";
    else if (view == LibraryView::Playlist)
        sql += "p.position,t.id";
    else
        sql += "t.title COLLATE NOCASE,t.artist COLLATE NOCASE,t.id";
    Statement s(db_, sql);
    int i = 1;
    if (view == LibraryView::Playlist)
        s.bind(i++, playlist);
    if (!query.empty()) {
        auto q = escapeLike(query);
        s.bind(i++, q).bind(i++, q).bind(i++, q);
    }
    std::vector<Track> result;
    while (s.row())
        result.push_back(getTrack(s));
    return result;
}
void Store::favorite(int64_t id, bool value) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "UPDATE tracks SET favorite=? WHERE id=?");
    s.bind(1, (int64_t)value).bind(2, id).row();
}
void Store::played(int64_t id) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "UPDATE tracks SET plays=plays+1,last_played=? WHERE id=?");
    s.bind(1, unixTime()).bind(2, id).row();
}
void Store::remove(int64_t id) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "DELETE FROM tracks WHERE id=?");
    s.bind(1, id).row();
}
void Store::edit(const Track &t) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "UPDATE tracks SET title=?,artist=?,album=?,art=?,lyrics=? WHERE id=?");
    s.bind(1, t.title)
        .bind(2, t.artist)
        .bind(3, t.album)
        .bind(4, t.art)
        .bind(5, t.lyrics)
        .bind(6, t.id)
        .row();
}
std::vector<std::pair<int64_t, std::string>> Store::playlists() {
    std::lock_guard lock(mutex_);
    Statement s(db_, "SELECT id,name FROM playlists ORDER BY name COLLATE NOCASE");
    std::vector<std::pair<int64_t, std::string>> v;
    while (s.row())
        v.emplace_back(s.integer(0), s.text(1));
    return v;
}
int64_t Store::createPlaylist(std::string_view name) {
    if (name.empty() || name.size() > 1024)
        throw std::runtime_error("プレイリスト名を入力してください。");
    std::lock_guard lock(mutex_);
    Statement s(db_, "INSERT INTO playlists(name) VALUES(?) RETURNING id");
    s.bind(1, name);
    s.row();
    return s.integer(0);
}
void Store::addToPlaylist(int64_t p, int64_t t) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "INSERT OR IGNORE INTO playlist_tracks(playlist,track,position) SELECT "
                     "?,?,COALESCE(MAX(position),0)+1 FROM playlist_tracks WHERE playlist=?");
    s.bind(1, p).bind(2, t).bind(3, p).row();
}
void Store::removeFromPlaylist(int64_t p, int64_t t) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "DELETE FROM playlist_tracks WHERE playlist=? AND track=?");
    s.bind(1, p).bind(2, t).row();
}
void Store::importM3u(const fs::path &path, int64_t playlist) {
    auto data = readFile(path, 4 * 1024 * 1024);
    if (data.starts_with("\xEF\xBB\xBF"))
        data.erase(0, 3);
    std::istringstream in(data);
    std::string line;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r')
            line.pop_back();
        if (line.empty() || line.front() == '#')
            continue;
        auto p = fs::path(wide(line));
        if (p.is_relative())
            p = path.parent_path() / p;
        auto t = trackByPath(p);
        if (t)
            addToPlaylist(playlist, t->id);
    }
}
void Store::exportM3u(const fs::path &path, int64_t playlist) {
    std::string out = "#EXTM3U\n";
    for (auto &t : tracks(LibraryView::Playlist, {}, 0, playlist)) {
        auto title = t.artist + " - " + t.title;
        std::replace(title.begin(), title.end(), '\n', ' ');
        out += "#EXTINF:" + std::to_string((int)t.duration) + "," + title + "\n" + t.path + "\n";
    }
    atomicWrite(path, out);
}
void Store::addFolder(const fs::path &p) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "INSERT OR IGNORE INTO folders(path_key,path) VALUES(?,?)");
    s.bind(1, pathKey(p)).bind(2, utf8(fs::absolute(p).wstring())).row();
}
std::vector<fs::path> Store::folders() {
    std::lock_guard lock(mutex_);
    Statement s(db_, "SELECT path FROM folders");
    std::vector<fs::path> v;
    while (s.row())
        v.emplace_back(wide(s.text(0)));
    return v;
}
std::string Store::setting(std::string_view key, std::string_view fallback) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "SELECT value FROM settings WHERE key=?");
    s.bind(1, key);
    return s.row() ? s.text(0) : std::string(fallback);
}
void Store::setSetting(std::string_view key, std::string_view value) {
    std::lock_guard lock(mutex_);
    Statement s(
        db_,
        "INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value");
    s.bind(1, key).bind(2, value).row();
}
int64_t Store::enqueue(std::string_view kind, std::string_view input, std::string_view title,
                       const Json &options, std::string_view group) {
    std::lock_guard lock(mutex_);
    auto opts = options.dump();
    auto dedupe = std::string(kind) + "\n" + std::string(input) + "\n" + opts;
    Statement existing(db_,
                       "SELECT id FROM jobs WHERE dedupe=? AND state IN ('queued','running','publishing')");
    existing.bind(1, dedupe);
    if (existing.row())
        return existing.integer(0);
    if (kind == "download") {
        Statement saved(db_, "SELECT id,output FROM jobs WHERE kind='download' AND input=? AND "
                             "state='complete' ORDER BY id DESC");
        saved.bind(1, input);
        while (saved.row())
            if (fs::is_regular_file(wide(saved.text(1))))
                return saved.integer(0);
    }
    Statement s(db_, "INSERT INTO jobs(kind,input,title,options,group_name,dedupe,position) SELECT "
                     "?,?,?,?,?,?,COALESCE(MAX(position),0)+1 FROM jobs RETURNING id");
    s.bind(1, kind).bind(2, input).bind(3, title).bind(4, opts).bind(5, group).bind(6, dedupe);
    s.row();
    return s.integer(0);
}
std::optional<Job> Store::claim(int lane) {
    std::lock_guard lock(mutex_);
    Statement s(db_, std::string("SELECT ") + jobColumns + " FROM jobs WHERE state='queued' " +
                         std::string(lane == 1   ? "AND kind='download' "
                                     : lane == 2 ? "AND kind<>'download' "
                                                 : "") +
                         "ORDER BY position,id LIMIT 1");
    if (!s.row())
        return {};
    auto job = getJob(s);
    job.token = guid();
    Statement u(
        db_, "UPDATE jobs SET state='running',token=?,message='',progress=-1 WHERE id=? AND state='queued'");
    u.bind(1, job.token).bind(2, job.id).row();
    job.state = "running";
    return job;
}
std::vector<Job> Store::jobs() {
    std::lock_guard lock(mutex_);
    Statement s(
        db_,
        std::string("SELECT ") + jobColumns +
            " FROM jobs ORDER BY CASE WHEN state IN ('running','publishing') THEN 0 WHEN state='queued' THEN "
            "1 ELSE 2 END,CASE WHEN state IN ('queued','running','publishing') THEN position ELSE -id END");
    std::vector<Job> v;
    while (s.row())
        v.push_back(getJob(s));
    return v;
}
void Store::progress(const Job &j, double p, std::string_view message) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "UPDATE jobs SET progress=?,message=? WHERE id=? AND token=? AND state='running'");
    s.bind(1, std::isfinite(p) ? std::clamp(p, -1., 1.) : -1.)
        .bind(2, message)
        .bind(3, j.id)
        .bind(4, j.token)
        .row();
}
bool Store::finish(const Job &j, std::string_view state, std::string_view message, std::string_view output) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "UPDATE jobs SET state=?,message=?,output=?,progress=? WHERE id=? AND token=? AND state "
                     "IN ('running','publishing')");
    s.bind(1, state)
        .bind(2, message)
        .bind(3, output)
        .bind(4, state == "complete" ? 1. : -1.)
        .bind(5, j.id)
        .bind(6, j.token)
        .row();
    return sqlite3_changes(db_) > 0;
}
bool Store::publish(const Job &j, const fs::path &staged, const fs::path &destination) {
    if (!fs::is_regular_file(staged) || fs::file_size(staged) == 0)
        throw std::runtime_error("出力ファイルを確認できません。");
    auto digest = sha256(staged);
    std::lock_guard lock(mutex_);
    if (!active(j))
        return false;
    if (fs::exists(destination))
        throw std::runtime_error("保存先に同名のファイルがあります。");
    Statement s(db_, "UPDATE jobs SET state='publishing',output=?,publication_sha256=? WHERE id=? AND "
                     "token=? AND state='running'");
    s.bind(1, utf8(destination.wstring())).bind(2, digest).bind(3, j.id).bind(4, j.token).row();
    // Destination is a sibling of the staging directory, so this is an atomic same-volume rename. Never
    // replace an original.
    if (!MoveFileExW(staged.c_str(), destination.c_str(), MOVEFILE_WRITE_THROUGH))
        throw std::runtime_error("出力先へ保存できません: " + utf8(winError()));
    return finish(j, "complete", "", utf8(destination.wstring()));
}
void Store::cancel(int64_t id) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "UPDATE jobs SET state='cancelled',message='中止しました',progress=-1,token='' WHERE "
                     "id=? AND state IN ('queued','running')");
    s.bind(1, id).row();
}
void Store::cancelAll() {
    std::lock_guard lock(mutex_);
    exec("UPDATE jobs SET state='cancelled',message='中止しました',progress=-1,token='' WHERE state IN "
         "('queued','running')");
}
void Store::retry(int64_t id) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "UPDATE OR IGNORE jobs SET state='queued',message='',progress=-1,token='',output='' "
                     "WHERE id=? AND state IN ('failed','cancelled')");
    s.bind(1, id).row();
}
void Store::moveJob(int64_t id, int direction) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "SELECT id,position FROM jobs WHERE state='queued' ORDER BY position,id");
    std::vector<std::pair<int64_t, int64_t>> v;
    while (s.row())
        v.emplace_back(s.integer(0), s.integer(1));
    for (size_t i = 0; i < v.size(); ++i)
        if (v[i].first == id) {
            auto target = (int64_t)i + (direction < 0 ? -1 : 1);
            if (target < 0 || target >= (int64_t)v.size())
                return;
            exec("BEGIN IMMEDIATE");
            try {
                Statement a(db_, "UPDATE jobs SET position=? WHERE id=?");
                a.bind(1, v[(size_t)target].second).bind(2, id).row();
                Statement b(db_, "UPDATE jobs SET position=? WHERE id=?");
                b.bind(1, v[i].second).bind(2, v[(size_t)target].first).row();
                exec("COMMIT");
            } catch (...) {
                exec("ROLLBACK");
                throw;
            }
            return;
        }
}
bool Store::active(const Job &j) {
    std::lock_guard lock(mutex_);
    Statement s(db_, "SELECT 1 FROM jobs WHERE id=? AND token=? AND state IN ('running','publishing')");
    s.bind(1, j.id).bind(2, j.token);
    return s.row();
}
void Store::recover() {
    std::lock_guard lock(mutex_);
    for (auto &j : jobs())
        if (j.state == "publishing" && fs::is_regular_file(wide(j.output)) &&
            fs::file_size(wide(j.output)) > 0) {
            Statement receipt(db_, "SELECT publication_sha256 FROM jobs WHERE id=?");
            receipt.bind(1, j.id);
            if (receipt.row() && !receipt.text(0).empty() && sha256(wide(j.output)) == receipt.text(0))
                finish(j, "complete", "", j.output);
        }
    exec("UPDATE jobs SET "
         "state='failed',message='前回の処理が中断されました。再試行できます。',token='',progress=-1 WHERE "
         "state IN ('running','publishing')");
}
int64_t Store::count() {
    std::lock_guard lock(mutex_);
    Statement s(db_, "SELECT COUNT(*) FROM tracks");
    s.row();
    return s.integer(0);
}
} // namespace tk
