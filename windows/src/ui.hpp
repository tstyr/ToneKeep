#pragma once
#include "audio.hpp"
#include "jobs.hpp"
#include "system.hpp"
#include <commctrl.h>
#include <d2d1.h>
#include <deque>
#include <dwrite.h>
#include <map>
#include <wincodec.h>
namespace tk {
constexpr UINT WM_REFRESH = WM_APP + 1, WM_AUDIO = WM_APP + 2, WM_RESULT = WM_APP + 3;
enum class Screen {
    Added,
    Recent,
    Albums,
    Artists,
    Songs,
    Favorites,
    Playlists,
    Search,
    Pitch,
    Jobs,
    Now,
    Settings,
    Queue
};
class App {
    HINSTANCE instance_;
    Handle instanceMutex_;
    HWND window_{}, list_{}, query_{}, sort_{}, format_{}, key_{}, formants_{}, seek_{}, volume_{}, detail_{},
        lyricList_{};
    std::map<int, HWND> buttons_;
    Store store_;
    std::unique_ptr<Audio> audio_;
    std::unique_ptr<Jobs> jobs_;
    std::unique_ptr<SystemIntegration> system_;
    std::jthread searchWorker_, waveWorker_, previewWorker_;
    std::jthread artworkWorker_;
    std::mutex artworkMutex_;
    std::condition_variable_any artworkWake_;
    std::deque<std::string> artworkRequests_;
    std::set<std::string> artworkPending_;
    std::map<std::string, int> artworkIndexes_;
    std::vector<Track> tracks_;
    std::vector<SearchResult> results_;
    std::vector<Job> tasks_;
    std::vector<int64_t> queue_;
    std::vector<std::pair<int64_t, std::string>> playlists_;
    std::vector<float> wave_;
    std::vector<Lyric> lyrics_;
    std::optional<Track> pitchTrack_;
    std::optional<Track> originalBeforePreview_;
    std::optional<Track> processedPreview_;
    std::optional<Track> nowTrack_;
    std::deque<std::function<void()>> mailbox_;
    std::mutex mailboxMutex_;
    Screen screen_ = Screen::Added;
    int64_t playlist_ = 0;
    bool dark_ = true, closing_ = false, searching_ = false, previewing_ = false, mini_ = false,
         shuffle_ = false;
    int repeat_ = 0, sortIndex_ = 0;
    int queuePosition_ = -1;
    int nextQueuePosition_ = -1;
    uint64_t displayedTrackSerial_ = 0, nextQueueSerial_ = 0;
    bool studioPlaying_ = false;
    int formatIndex_ = 0;
    bool soundcloud_ = false;
    UINT dpi_ = 96;
    double previewStart_ = 0;
    std::string notice_, groupFilter_, theme_ = "system";
    std::string pendingPitch_;
    std::wstring title_;
    uint64_t searchGeneration_ = 0, previewGeneration_ = 0;
    ComPtr<ID2D1Factory> d2d_;
    ComPtr<ID2D1HwndRenderTarget> target_;
    ComPtr<IDWriteFactory> write_;
    ComPtr<IWICImagingFactory> wic_;
    std::map<int, ComPtr<IDWriteTextFormat>> textFormats_;
    std::map<std::string, ComPtr<ID2D1Bitmap>> artwork_;
    HFONT font_{}, smallFont_{}, boldFont_{};
    HFONT lyricFont_{}, lyricBoldFont_{};
    int activeLyric_ = -1;
    std::string displayedLyrics_;
    HBRUSH backgroundBrush_{}, panelBrush_{};
    HIMAGELIST rowImages_{};
    HIMAGELIST albumImages_{};
    bool albumsGrid_ = false;
    bool firstPaint_ = true;
    RECT restoreRect_{};
    int px(float dip) const {
        return MulDiv((int)std::lround(dip), dpi_, 96);
    }
    float dip(int pixels) const {
        return pixels * 96.f / dpi_;
    }
    void initialize();
    void layout();
    void paint();
    void drawButton(DRAWITEMSTRUCT *item);
    void applyTheme();
    void navigate(Screen screen);
    void refresh(bool reload = true);
    void updatePlayback();
    void command(int id);
    void contextMenu(POINT point);
    void playSelected();
    void playTrack(const Track &track, bool replaceQueue = false);
    void next(int direction = 1);
    void selectPitch(const Track &track);
    void beginSearch();
    void saveSelected();
    void importFiles(bool folder = false);
    void startPreview();
    void restoreOriginal();
    void enqueuePitch();
    void drainMailbox();
    void post(std::function<void()> function);
    std::vector<int> selected() const;
    std::optional<Track> selectedTrack() const;
    void setColumns(const std::vector<std::pair<std::wstring, int>> &columns);
    HWND button(int id, const wchar_t *caption);
    std::vector<fs::path> openFiles(bool folder = false, const wchar_t *filter = nullptr,
                                    bool multiple = true);
    std::optional<fs::path> saveFile(const wchar_t *extension, const wchar_t *filter);
    std::optional<std::wstring> prompt(const wchar_t *title, const wchar_t *label,
                                       const std::wstring &value = {});
    void editMetadata(Track track);
    void text(std::wstring_view value, D2D1_RECT_F rect, int size, D2D1_COLOR_F color, bool bold = false);
    void cover(const Track &track, D2D1_RECT_F rect);
    void requestArtwork(int first, int last);
    void fill(D2D1_RECT_F rect, D2D1_COLOR_F color, float radius = 0);
    static LRESULT CALLBACK windowProc(HWND, UINT, WPARAM, LPARAM);
    LRESULT message(UINT, WPARAM, LPARAM);

  public:
    explicit App(HINSTANCE instance);
    ~App();
    int run(int show, const std::vector<std::wstring> &arguments);
};
} // namespace tk
