#pragma once
#include "common.hpp"
#include <sqlite3.h>
namespace tk {
enum class LibraryView {
    RecentAdded,
    RecentPlayed,
    Albums,
    Artists,
    Songs,
    Favorites,
    Playlist
};
class Store {
    sqlite3 *db_ = nullptr;
    mutable std::recursive_mutex mutex_;

  public:
    explicit Store(const fs::path &database);
    ~Store();
    Store(const Store &) = delete;
    void exec(std::string_view sql);
    int64_t upsert(const Track &track);
    std::optional<Track> track(int64_t id);
    std::optional<Track> trackByPath(const fs::path &path);
    std::vector<Track> tracks(LibraryView view = LibraryView::Songs, std::string_view query = {},
                              int sort = 0, int64_t playlist = 0);
    Json range(int64_t id);
    Json rangeByHash(std::string_view hash);
    Json sharedRange(std::string_view hash);
    void importRanges(const Json& data);
    bool saveRange(int64_t id, const Json& document, const Job* job = nullptr, const Track* source = nullptr);
    void linkPitch(const Track& parent, const Track& derived, int64_t child, int semitones);
    std::pair<int64_t,int> rangeOrigin(int64_t id);
    Json trackLyrics(const Track& track);
    void saveLyrics(int64_t id,const Json& lyrics);
    void favorite(int64_t id, bool value);
    void played(int64_t id);
    void remove(int64_t id);
    void edit(const Track &track);
    std::vector<std::pair<int64_t, std::string>> playlists();
    int64_t createPlaylist(std::string_view name);
    void addToPlaylist(int64_t playlist, int64_t track);
    void removeFromPlaylist(int64_t playlist, int64_t track);
    void importM3u(const fs::path &path, int64_t playlist);
    void exportM3u(const fs::path &path, int64_t playlist);
    void addFolder(const fs::path &path);
    std::vector<fs::path> folders();
    std::string setting(std::string_view key, std::string_view fallback = {});
    void setSetting(std::string_view key, std::string_view value);
    int64_t enqueue(std::string_view kind, std::string_view input, std::string_view title,
                    const Json &options = Json::object(), std::string_view group = {});
    std::optional<Job> claim(int lane = 0);
    std::vector<Job> jobs();
    void progress(const Job &job, double value, std::string_view message);
    bool finish(const Job &job, std::string_view state, std::string_view message,
                std::string_view output = {});
    bool publish(const Job &job, const fs::path &staged, const fs::path &destination);
    void cancel(int64_t id);
    void cancelAll();
    void retry(int64_t id);
    void moveJob(int64_t id, int direction);
    bool active(const Job &job);
    void recover();
    int64_t count();
};
} // namespace tk
