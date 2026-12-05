#include "ui.hpp"
#include <dwmapi.h>
#include <fstream>
#include <initguid.h>
#include <oleacc.h>
#include <random>
#include <shellapi.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <uxtheme.h>
#include <windowsx.h>
namespace tk {
namespace {
enum {
    NavBase = 100,
    AddFiles = 200,
    AddFolder,
    SearchGo,
    Save,
    Preview,
    Export,
    ChoosePitch,
    Original,
    PlaylistNew,
    PlaylistImport,
    PlaylistExport,
    Destination,
    ThemeSystem,
    ThemeDark,
    ThemeLight,
    QueueShow,
    NowShow,
    Previous,
    Play,
    Next,
    Shuffle,
    Repeat,
    Favorite,
    Mini,
    Stop,
    Update,
    Retry,
    Cancel,
    CancelAll,
    QueueRemove,
    QueueUp,
    QueueDown,
    Rescan,
    RemoveTrack,
    EditTrack,
    Reveal,
    ArtSet,
    LyricsSet,
    PlaylistAdd,
    Topmost
};
COLORREF rgb(unsigned hex) {
    return RGB((hex >> 16) & 255, (hex >> 8) & 255, hex & 255);
}
D2D1_COLOR_F color(unsigned hex, float alpha = 1) {
    return D2D1::ColorF(hex, alpha);
}
unsigned bg(bool d) {
    return d ? 0x171a18 : 0xf8f9f6;
}
unsigned panel(bool d) {
    return d ? 0x101310 : 0xeff2ec;
}
unsigned fg(bool d) {
    return d ? 0xf0f3ed : 0x202820;
}
unsigned muted(bool d) {
    return d ? 0x929c92 : 0x677365;
}
unsigned accent(bool d) {
    return d ? 0xb0c8aa : 0x365e40;
}
std::wstring windowText(HWND h) {
    int n = GetWindowTextLengthW(h);
    std::wstring v((size_t)n + 1, L'\0');
    GetWindowTextW(h, v.data(), n + 1);
    v.resize(n);
    return v;
}
std::wstring screenTitle(Screen s) {
    switch (s) {
    case Screen::Added:
        return L"最近追加した曲";
    case Screen::Recent:
        return L"最近再生した曲";
    case Screen::Albums:
        return L"アルバム";
    case Screen::Artists:
        return L"アーティスト";
    case Screen::Songs:
        return L"曲";
    case Screen::Favorites:
        return L"お気に入り";
    case Screen::Playlists:
        return L"プレイリスト";
    case Screen::Search:
        return L"音源検索";
    case Screen::Pitch:
        return L"キー変更";
    case Screen::Jobs:
        return L"処理一覧";
    case Screen::Now:
        return L"再生中";
    case Screen::Settings:
        return L"設定";
    case Screen::Queue:
        return L"再生キュー";
    }
    return L"ToneKeep";
}
LibraryView libraryView(Screen s) {
    switch (s) {
    case Screen::Added:
        return LibraryView::RecentAdded;
    case Screen::Recent:
        return LibraryView::RecentPlayed;
    case Screen::Albums:
        return LibraryView::Albums;
    case Screen::Artists:
        return LibraryView::Artists;
    case Screen::Favorites:
        return LibraryView::Favorites;
    case Screen::Playlists:
        return LibraryView::Playlist;
    default:
        return LibraryView::Songs;
    }
}
bool libraryScreen(Screen s) {
    return (int)s <= (int)Screen::Playlists;
}
std::wstring jobState(const Job &j) {
    if (j.state == "queued")
        return L"待機中";
    if (j.state == "running" || j.state == "publishing")
        return wide(j.message.empty() ? "処理中" : j.message);
    if (j.state == "complete")
        return L"完了";
    if (j.state == "cancelled")
        return L"中止";
    return wide(j.message.empty() ? "失敗" : j.message);
}
} // namespace
App::App(HINSTANCE instance) : instance_(instance), store_(dataDir() / L"library.db") {}
App::~App() {
    closing_ = true;
    artworkWorker_.request_stop();
    artworkWake_.notify_all();
    if (artworkWorker_.joinable())
        artworkWorker_.join();
    if (albumImages_)
        ImageList_Destroy(albumImages_);
    searchWorker_.request_stop();
    waveWorker_.request_stop();
    previewWorker_.request_stop();
    jobs_.reset();
    audio_.reset();
    if (searchWorker_.joinable())
        searchWorker_.join();
    if (waveWorker_.joinable())
        waveWorker_.join();
    if (previewWorker_.joinable())
        previewWorker_.join();
    if (lyricFont_)
        DeleteObject(lyricFont_);
    if (lyricBoldFont_)
        DeleteObject(lyricBoldFont_);
    if (font_)
        DeleteObject(font_);
    if (smallFont_)
        DeleteObject(smallFont_);
    if (boldFont_)
        DeleteObject(boldFont_);
    if (backgroundBrush_)
        DeleteObject(backgroundBrush_);
    if (panelBrush_)
        DeleteObject(panelBrush_);
    if (rowImages_)
        ImageList_Destroy(rowImages_);
}
HWND App::button(int id, const wchar_t *caption) {
    auto h = CreateWindowExW(0, L"BUTTON", caption, WS_CHILD | WS_TABSTOP | BS_OWNERDRAW, 0, 0, 0, 0, window_,
                             (HMENU)(INT_PTR)id, instance_, nullptr);
    buttons_[id] = h;
    return h;
}
void App::initialize() {
    dpi_ = GetDpiForWindow(window_);
    check(D2D1CreateFactory(D2D1_FACTORY_TYPE_SINGLE_THREADED, d2d_.GetAddressOf()), "Direct2D");
    check(DWriteCreateFactory(DWRITE_FACTORY_TYPE_SHARED, __uuidof(IDWriteFactory),
                              (IUnknown **)write_.GetAddressOf()),
          "DirectWrite");
    check(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&wic_)),
          "Artwork decoder");
    INITCOMMONCONTROLSEX controls{sizeof(controls), ICC_LISTVIEW_CLASSES | ICC_BAR_CLASSES};
    InitCommonControlsEx(&controls);
    list_ = CreateWindowExW(0, WC_LISTVIEWW, L"曲一覧",
                            WS_CHILD | WS_TABSTOP | LVS_REPORT | LVS_OWNERDATA | LVS_SHOWSELALWAYS, 0, 0, 0,
                            0, window_, (HMENU)10, instance_, nullptr);
    ListView_SetExtendedListViewStyle(list_, LVS_EX_FULLROWSELECT | LVS_EX_DOUBLEBUFFER | LVS_EX_LABELTIP);
    SetWindowSubclass(
        list_,
        [](HWND h, UINT m, WPARAM w, LPARAM l, UINT_PTR, DWORD_PTR) -> LRESULT {
            if (m == WM_NOTIFY && ((NMHDR *)l)->hwndFrom == ListView_GetHeader(h) &&
                ((NMHDR *)l)->code == NM_CUSTOMDRAW)
                return SendMessageW(GetParent(h), m, w, l);
            return DefSubclassProc(h, m, w, l);
        },
        1, 0);
    lyricList_ = CreateWindowExW(0, L"LISTBOX", L"歌詞",
                                 WS_CHILD | WS_TABSTOP | WS_VSCROLL | LBS_OWNERDRAWFIXED | LBS_HASSTRINGS |
                                     LBS_NOTIFY | LBS_NOINTEGRALHEIGHT,
                                 0, 0, 0, 0, window_, (HMENU)19, instance_, nullptr);
    query_ = CreateWindowExW(0, L"EDIT", L"", WS_CHILD | WS_TABSTOP | ES_AUTOHSCROLL, 0, 0, 0, 0, window_,
                             (HMENU)11, instance_, nullptr);
    sort_ = button(12, L"並び順 · 標準");
    formatIndex_ = std::clamp(std::atoi(store_.setting("format", "0").c_str()), 0, 5);
    static const wchar_t *labels[] = {L"FLAC · 24bit",  L"WAV · 24bit",    L"MP3 · 320kbps",
                                      L"AAC · 256kbps", L"Opus · 192kbps", L"Vorbis · 品質8"};
    format_ = button(13, labels[formatIndex_]);
    button(700, L"YouTube");
    key_ = CreateWindowExW(0, TRACKBAR_CLASSW, L"半音数", WS_CHILD | WS_TABSTOP | TBS_HORZ | TBS_AUTOTICKS, 0,
                           0, 0, 0, window_, (HMENU)14, instance_, nullptr);
    SendMessageW(key_, TBM_SETRANGE, TRUE, MAKELPARAM(-12, 12));
    SendMessageW(key_, TBM_SETTICFREQ, 1, 0);
    formants_ = CreateWindowExW(0, L"BUTTON", L"フォルマント保持", WS_CHILD | WS_TABSTOP | BS_AUTOCHECKBOX, 0,
                                0, 0, 0, window_, (HMENU)15, instance_, nullptr);
    SendMessageW(formants_, BM_SETCHECK, BST_CHECKED, 0);
    seek_ = CreateWindowExW(0, TRACKBAR_CLASSW, L"再生位置", WS_CHILD | WS_TABSTOP | TBS_HORZ | TBS_NOTICKS,
                            0, 0, 0, 0, window_, (HMENU)16, instance_, nullptr);
    SendMessageW(seek_, TBM_SETRANGE, TRUE, MAKELPARAM(0, 10000));
    volume_ = CreateWindowExW(0, TRACKBAR_CLASSW, L"音量", WS_CHILD | WS_TABSTOP | TBS_HORZ | TBS_NOTICKS, 0,
                              0, 0, 0, window_, (HMENU)17, instance_, nullptr);
    SendMessageW(volume_, TBM_SETRANGE, TRUE, MAKELPARAM(0, 100));
    SendMessageW(volume_, TBM_SETPOS, TRUE, 75);
    detail_ = CreateWindowExW(0, L"STATIC", L"", WS_CHILD | SS_LEFT, 0, 0, 0, 0, window_, (HMENU)18,
                              instance_, nullptr);
    for (int i = 0; i <= 9; ++i)
        button(NavBase + i, screenTitle((Screen)i).c_str());
    button(AddFiles, L"曲を追加");
    button(AddFolder, L"フォルダー");
    button(SearchGo, L"検索");
    button(Save, L"保存");
    button(Preview, L"試聴");
    button(Export, L"書き出す");
    button(ChoosePitch, L"音源を選ぶ");
    button(Original, L"原音 A/B");
    button(PlaylistNew, L"新規");
    button(PlaylistImport, L"M3U8を開く");
    button(PlaylistExport, L"M3U8に保存");
    button(Destination, L"保存先を変更");
    button(ThemeSystem, L"システム");
    button(ThemeDark, L"ダーク");
    button(ThemeLight, L"ライト");
    button(QueueShow, L"再生キュー");
    button(NowShow, L"再生中");
    button(Previous, L"前の曲");
    button(Play, L"再生");
    button(Next, L"次の曲");
    button(Shuffle, L"シャッフル");
    button(Repeat, L"リピート");
    button(Favorite, L"お気に入り");
    button(Mini, L"小さく表示");
    button(Stop, L"停止");
    button(Update, L"yt-dlpを更新");
    button(Retry, L"再試行");
    button(Cancel, L"中止");
    button(CancelAll, L"すべて中止");
    button(Rescan, L"フォルダーを再確認");
    button(Topmost, L"最前面");
    button(NavBase + 11, L"設定");
    ComPtr<IAccPropServices> accessibility;
    if (SUCCEEDED(CoCreateInstance(CLSID_AccPropServices, nullptr, CLSCTX_INPROC_SERVER,
                                   IID_PPV_ARGS(&accessibility)))) {
        for (auto &entry : std::vector<std::pair<HWND, const wchar_t *>>{{seek_, L"再生位置"},
                                                                         {volume_, L"音量"},
                                                                         {key_, L"半音数"},
                                                                         {query_, L"検索"},
                                                                         {list_, L"ライブラリ"},
                                                                         {lyricList_, L"歌詞"}})
            accessibility->SetHwndPropStr(entry.first, OBJID_CLIENT, CHILDID_SELF, PROPID_ACC_NAME,
                                          entry.second);
    }
    audio_ = std::make_unique<Audio>([this](bool ended, uint64_t generation) {
        PostMessageW(window_, WM_AUDIO, ended ? 1 : 0, (LPARAM)generation);
    });
    system_ = std::make_unique<SystemIntegration>(window_);
    jobs_ = std::make_unique<Jobs>(store_, [this] { PostMessageW(window_, WM_REFRESH, 0, 0); });
    artworkWorker_ = std::jthread([this](std::stop_token stop) {
        ComApartment apartment;
        ComPtr<IWICImagingFactory> factory;
        if (FAILED(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER,
                                    IID_PPV_ARGS(&factory))))
            return;
        while (!stop.stop_requested()) {
            std::string path;
            {
                std::unique_lock lock(artworkMutex_);
                if (!artworkWake_.wait(lock, stop, [&] { return !artworkRequests_.empty(); }))
                    break;
                path = std::move(artworkRequests_.front());
                artworkRequests_.pop_front();
            }
            try {
                ComPtr<IWICBitmapDecoder> decoder;
                check(factory->CreateDecoderFromFilename(wide(path).c_str(), nullptr, GENERIC_READ,
                                                         WICDecodeMetadataCacheOnLoad, &decoder),
                      "Artwork");
                ComPtr<IWICBitmapFrameDecode> frame;
                check(decoder->GetFrame(0, &frame), "Artwork frame");
                UINT width{}, height{};
                frame->GetSize(&width, &height);
                if (!width || !height || width > 20000 || height > 20000)
                    throw std::runtime_error("Artwork size");
                UINT edge = std::min(width, height);
                WICRect crop{(INT)(width - edge) / 2, (INT)(height - edge) / 2, (INT)edge, (INT)edge};
                ComPtr<IWICBitmapClipper> clip;
                factory->CreateBitmapClipper(&clip);
                check(clip->Initialize(frame.Get(), &crop), "Artwork crop");
                ComPtr<IWICBitmapScaler> scaler;
                factory->CreateBitmapScaler(&scaler);
                int size = MulDiv(160, (int)GetDpiForWindow(window_), 96);
                check(scaler->Initialize(clip.Get(), size, size, WICBitmapInterpolationModeFant),
                      "Artwork scaling");
                ComPtr<IWICFormatConverter> converter;
                factory->CreateFormatConverter(&converter);
                check(converter->Initialize(scaler.Get(), GUID_WICPixelFormat32bppPBGRA,
                                            WICBitmapDitherTypeNone, nullptr, 0, WICBitmapPaletteTypeCustom),
                      "Artwork conversion");
                std::vector<std::byte> pixels(size * size * 4);
                check(converter->CopyPixels(nullptr, size * 4, (UINT)pixels.size(), (BYTE *)pixels.data()),
                      "Artwork pixels");
                post([this, path, pixels = std::move(pixels), size] {
                    if (!albumImages_)
                        return;
                    BITMAPINFO info{};
                    info.bmiHeader = {sizeof(BITMAPINFOHEADER), size, -size, 1, 32, BI_RGB, 0, 0, 0, 0, 0};
                    void *bits = nullptr;
                    HBITMAP bitmap = CreateDIBSection(nullptr, &info, DIB_RGB_COLORS, &bits, nullptr, 0);
                    if (!bitmap)
                        return;
                    memcpy(bits, pixels.data(), pixels.size());
                    int slot = ImageList_GetImageCount(albumImages_);
                    if (slot < 97)
                        slot = ImageList_Add(albumImages_, bitmap, nullptr);
                    else {
                        static int next = 1;
                        slot = next;
                        next = next % 96 + 1;
                        for (auto it = artworkIndexes_.begin(); it != artworkIndexes_.end();)
                            if (it->second == slot)
                                it = artworkIndexes_.erase(it);
                            else
                                ++it;
                        ImageList_Replace(albumImages_, slot, bitmap, nullptr);
                    }
                    DeleteObject(bitmap);
                    artworkIndexes_[path] = slot;
                    {
                        std::lock_guard lock(artworkMutex_);
                        artworkPending_.erase(path);
                    }
                    if (albumsGrid_)
                        InvalidateRect(list_, nullptr, FALSE);
                });
            } catch (...) {
                post([this, path] {
                    std::lock_guard lock(artworkMutex_);
                    artworkPending_.erase(path);
                });
            }
        }
    });
    float savedVolume = std::clamp((float)std::atof(store_.setting("volume", "0.75").c_str()), 0.f, 1.f);
    audio_->volume(savedVolume);
    SendMessageW(volume_, TBM_SETPOS, TRUE, (LPARAM)(savedVolume * 100));
    shuffle_ = store_.setting("shuffle", "0") == "1";
    repeat_ = std::clamp(std::atoi(store_.setting("repeat", "0").c_str()), 0, 2);
    theme_ = store_.setting("theme", "system");
    applyTheme();
    int last = std::atoi(store_.setting("screen", "0").c_str());
    screen_ = (Screen)std::clamp(last, 0, 11);
    if (screen_ == Screen::Pitch)
        screen_ = Screen::Added;
    playlist_ = std::atoll(store_.setting("playlist", "0").c_str());
    try {
        auto ids = Json::parse(store_.setting("queue", "[]"));
        for (auto &id : ids)
            if (id.is_number_integer())
                queue_.push_back(id.get<int64_t>());
    } catch (...) {
    }
    auto lastTrack = store_.track(std::atoll(store_.setting("track", "0").c_str()));
    if (lastTrack && fs::is_regular_file(wide(lastTrack->path))) {
        nowTrack_ = lastTrack;
        double pos = std::atof(store_.setting("position", "0").c_str());
        audio_->play(*lastTrack, pos, true);
        displayedTrackSerial_ = audio_->snapshot().trackSerial;
        lyrics_ = parseLrc(lastTrack->lyrics);
    }
    if (screen_ == Screen::Now && !nowTrack_)
        screen_ = Screen::Added;
    navigate(screen_);
    DragAcceptFiles(window_, TRUE);
    SetTimer(window_, 2, 1000, nullptr);
}
void App::applyTheme() {
    DWORD light = 1, size = sizeof light;
    RegGetValueW(HKEY_CURRENT_USER, L"Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                 L"AppsUseLightTheme", RRF_RT_REG_DWORD, nullptr, &light, &size);
    HIGHCONTRASTW high{sizeof(high)};
    SystemParametersInfoW(SPI_GETHIGHCONTRAST, sizeof(high), &high, 0);
    dark_ = theme_ == "dark" || (theme_ == "system" && !light);
    if (high.dwFlags & HCF_HIGHCONTRASTON)
        dark_ = GetRValue(GetSysColor(COLOR_WINDOW)) < 128;
    if (font_)
        DeleteObject(font_);
    if (smallFont_)
        DeleteObject(smallFont_);
    if (boldFont_)
        DeleteObject(boldFont_);
    font_ = CreateFontW(-px(14), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
                        CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Yu Gothic UI");
    smallFont_ =
        CreateFontW(-px(12), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
                    CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Yu Gothic UI");
    boldFont_ =
        CreateFontW(-px(14), 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
                    CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Yu Gothic UI");
    if (lyricFont_)
        DeleteObject(lyricFont_);
    if (lyricBoldFont_)
        DeleteObject(lyricBoldFont_);
    lyricFont_ =
        CreateFontW(-px(18), 0, 0, 0, FW_NORMAL, FALSE, FALSE, FALSE, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
                    CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Yu Gothic UI");
    lyricBoldFont_ =
        CreateFontW(-px(20), 0, 0, 0, FW_SEMIBOLD, FALSE, FALSE, FALSE, DEFAULT_CHARSET, OUT_DEFAULT_PRECIS,
                    CLIP_DEFAULT_PRECIS, CLEARTYPE_QUALITY, DEFAULT_PITCH, L"Yu Gothic UI");
    SendMessageW(lyricList_, LB_SETITEMHEIGHT, 0, px(42));
    for (auto &[id, h] : buttons_)
        SendMessageW(h, WM_SETFONT, (WPARAM)font_, TRUE);
    for (auto h : {list_, query_, sort_, format_, key_, formants_, seek_, volume_, detail_})
        SendMessageW(h, WM_SETFONT, (WPARAM)font_, TRUE);
    if (backgroundBrush_)
        DeleteObject(backgroundBrush_);
    if (panelBrush_)
        DeleteObject(panelBrush_);
    backgroundBrush_ = CreateSolidBrush(rgb(bg(dark_)));
    panelBrush_ = CreateSolidBrush(rgb(panel(dark_)));
    ListView_SetBkColor(list_, rgb(bg(dark_)));
    ListView_SetTextBkColor(list_, rgb(bg(dark_)));
    ListView_SetTextColor(list_, rgb(fg(dark_)));
    SetWindowTheme(list_, dark_ ? L"DarkMode_Explorer" : L"Explorer", nullptr);
    BOOL dark = dark_;
    DwmSetWindowAttribute(window_, 20, &dark, sizeof dark);
    SetWindowTheme(ListView_GetHeader(list_), L"", L"");
    if (!albumImages_) {
        albumImages_ = ImageList_Create(px(160), px(160), ILC_COLOR32, 8, 8);
        BITMAPINFO info{};
        info.bmiHeader = {sizeof(BITMAPINFOHEADER), px(160), -px(160), 1, 32, BI_RGB, 0, 0, 0, 0, 0};
        void *bits = nullptr;
        HBITMAP bitmap = CreateDIBSection(nullptr, &info, DIB_RGB_COLORS, &bits, nullptr, 0);
        if (bitmap) {
            auto data = (unsigned *)bits;
            for (int i = 0; i < px(160) * px(160); ++i)
                data[i] = 0xff374d3a;
            ImageList_Add(albumImages_, bitmap, nullptr);
            DeleteObject(bitmap);
        }
        ListView_SetImageList(list_, albumImages_, LVSIL_NORMAL);
    }
    if (rowImages_)
        ImageList_Destroy(rowImages_);
    rowImages_ = ImageList_Create(1, px(48), ILC_COLOR32, 1, 1);
    ListView_SetImageList(list_, rowImages_, LVSIL_SMALL);
    InvalidateRect(window_, nullptr, TRUE);
    InvalidateRect(list_, nullptr, TRUE);
}
void App::setColumns(const std::vector<std::pair<std::wstring, int>> &columns) {
    while (ListView_DeleteColumn(list_, 0)) {
    }
    int n = 0;
    for (auto &[label, width] : columns) {
        LVCOLUMNW c{};
        c.mask = LVCF_TEXT | LVCF_WIDTH;
        c.pszText = (LPWSTR)label.c_str();
        c.cx = px((float)width);
        ListView_InsertColumn(list_, n++, &c);
    }
}
void App::navigate(Screen screen) {
    if (screen_ == Screen::Search && screen != screen_) {
        searchWorker_.request_stop();
        ++searchGeneration_;
        searching_ = false;
    }
    screen_ = screen;
    notice_.clear();
    groupFilter_.clear();
    SetWindowTextW(query_, L"");
    store_.setSetting("screen", std::to_string((int)screen_));
    if (screen_ == Screen::Search)
        SendMessageW(query_, EM_SETCUEBANNER, TRUE,
                     (LPARAM)L"YouTube / SoundCloud の曲名、アーティスト、URL");
    else
        SendMessageW(query_, EM_SETCUEBANNER, TRUE, (LPARAM)L"ライブラリ内を検索");
    if (screen == Screen::Jobs)
        setColumns({{L"処理", 90}, {L"曲名", 280}, {L"状態", 350}, {L"進捗", 90}});
    else if (screen == Screen::Search)
        setColumns({{L"曲名", 350}, {L"アーティスト", 220}, {L"時間", 85}, {L"配信元", 100}});
    else if (screen == Screen::Playlists && playlist_ == 0)
        setColumns({{L"プレイリスト", 450}, {L"", 100}});
    else
        setColumns(
            {{L"曲名", 310}, {L"アーティスト", 210}, {L"アルバム", 210}, {L"時間", 75}, {L"形式", 90}});
    albumsGrid_ = screen_ == Screen::Albums;
    ListView_SetView(list_, albumsGrid_ ? LV_VIEW_ICON : LV_VIEW_DETAILS);
    ListView_SetIconSpacing(list_, px(190), px(220));
    refresh();
    layout();
    InvalidateRect(window_, nullptr, TRUE);
}
void App::refresh(bool reload) {
    title_ = screenTitle(screen_);
    if (reload) {
        if (libraryScreen(screen_)) {
            playlists_ = store_.playlists();
            tracks_ = store_.tracks(libraryView(screen_), utf8(windowText(query_)), sortIndex_, playlist_);
            if (!groupFilter_.empty()) {
                auto filter = Json::parse(groupFilter_);
                auto name = filter["name"].get<std::string>();
                auto artist = filter.value("artist", std::string{});
                bool album = filter.value("kind", std::string{}) == "album";
                std::erase_if(tracks_, [&](const Track &t) {
                    return album ? (t.album != name || t.artist != artist) : t.artist != name;
                });
                title_ = wide(name);
            }
            if (screen_ == Screen::Albums || screen_ == Screen::Artists) {
                std::map<std::string, Track> groups;
                for (auto &t : tracks_) {
                    std::string key = screen_ == Screen::Albums ? t.album + "\n" + t.artist : t.artist;
                    if (!groups.contains(key)) {
                        groups[key] = t;
                        if (screen_ == Screen::Albums)
                            groups[key].title = t.album.empty() ? "アルバム未設定" : t.album;
                        else
                            groups[key].title = t.artist.empty() ? "アーティスト未設定" : t.artist;
                    } else if (groups[key].art.empty() && !t.art.empty())
                        groups[key].art = t.art;
                }
                tracks_.clear();
                for (auto &[key, t] : groups)
                    tracks_.push_back(t);
            }
            if (screen_ == Screen::Playlists) {
                for (auto &[id, name] : playlists_)
                    if (id == playlist_)
                        title_ = wide(name);
            }
        } else if (screen_ == Screen::Jobs)
            tasks_ = store_.jobs();
        else if (screen_ == Screen::Queue) {
            tracks_.clear();
            for (auto id : queue_)
                if (auto t = store_.track(id))
                    tracks_.push_back(*t);
        }
    }
    int count = 0;
    if (screen_ == Screen::Search)
        count = (int)results_.size();
    else if (screen_ == Screen::Jobs)
        count = (int)tasks_.size();
    else if (screen_ == Screen::Playlists && !playlist_)
        count = (int)playlists_.size();
    else if (libraryScreen(screen_) || screen_ == Screen::Queue)
        count = (int)tracks_.size();
    ListView_SetItemCountEx(list_, count, LVSICF_NOINVALIDATEALL | LVSICF_NOSCROLL);
    if (albumsGrid_)
        requestArtwork(0, std::min(count - 1, 24));
    if (libraryScreen(screen_) && !mini_)
        ShowWindow(list_, count ? SW_SHOW : SW_HIDE);
    InvalidateRect(list_, nullptr, FALSE);
    InvalidateRect(window_, nullptr, FALSE);
}
void App::layout() {
    RECT r;
    GetClientRect(window_, &r);
    float w = dip(r.right), h = dip(r.bottom);
    float side = mini_ ? 0.f : 194.f, bottom = nowTrack_ ? 100.f : 0.f;
    for (auto &[id, b] : buttons_)
        ShowWindow(b, SW_HIDE);
    for (auto c : {list_, query_, sort_, format_, key_, formants_, detail_, lyricList_})
        ShowWindow(c, SW_HIDE);
    auto place = [&](HWND control, float x, float y, float width, float height) {
        SetWindowPos(control, nullptr, px(x), px(y), px(width), px(height),
                     SWP_NOZORDER | SWP_NOACTIVATE | SWP_SHOWWINDOW);
    };
    auto b = [&](int id, float x, float y, float width = 100, float height = 34) {
        place(buttons_.at(id), x, y, width, height);
    };
    if (!mini_) {
        for (int i = 0; i <= 9; ++i) {
            float y = i <= 6 ? 104.f + i * 39 : 414.f + (i - 7) * 39;
            b(NavBase + i, 16, y, 162, 34);
        }
        b(NavBase + 11, 16, h - bottom - 53, 162, 34);
        float x = side + 30, cw = w - x - 30;
        if (libraryScreen(screen_) || screen_ == Screen::Queue || screen_ == Screen::Search ||
            screen_ == Screen::Jobs) {
            if (screen_ != Screen::Jobs && screen_ != Screen::Queue) {
                place(query_, x, 86, std::max(180.f, cw - 310), 34);
            }
            if (libraryScreen(screen_)) {
                place(sort_, w - 310, 87, 280, 34);
                b(AddFiles, w - 256, 28, 106);
                b(AddFolder, w - 142, 28, 112);
            }
            if (screen_ == Screen::Search) {
                place(query_, x, 86, std::max(140.f, cw - 440), 34);
                b(700, w - 445, 86, 110);
                b(SearchGo, w - 324, 86, 94);
                b(Save, w - 218, 86, 94);
                b(Cancel, w - 112, 86, 82);
            }
            if (screen_ == Screen::Jobs) {
                b(Retry, x, 86, 90);
                b(Cancel, x + 100, 86, 90);
                b(CancelAll, x + 200, 86, 120);
            }
            float top = 142;
            if (screen_ == Screen::Playlists) {
                b(PlaylistNew, x, 132, 80);
                b(PlaylistImport, x + 90, 132, 132);
                b(PlaylistExport, x + 232, 132, 140);
                top = 182;
            }
            place(list_, x, top, cw, std::max(60.f, h - bottom - top - 42));
            if (libraryScreen(screen_) &&
                ((screen_ == Screen::Playlists && !playlist_) ? playlists_.empty() : tracks_.empty()))
                ShowWindow(list_, SW_HIDE);
        } else if (screen_ == Screen::Pitch) {
            b(ChoosePitch, x, 87, 130);
            if (pitchTrack_) {
                place(key_, x, 326, std::min(cw - 100, 600.f), 45);
                place(formants_, x, 391, 190, 30);
                place(format_, x + 220, 391, 210, 34);
                b(Preview, x, 457, 100);
                b(Original, x + 112, 457, 120);
                b(Export, x + 244, 457, 130);
            }
        } else if (screen_ == Screen::Now) {
            if (nowTrack_ && !nowTrack_->lyrics.empty()) {
                float edge = std::max(160.f, std::min({cw * .43f, h - 280, 380.f}));
                place(lyricList_, x + edge + 36, 344, cw - edge - 36, std::max(80.f, h - bottom - 362));
            }

            b(Mini, w - 166, 28, 136);
            b(QueueShow, w - 166, 74, 136);
        } else if (screen_ == Screen::Settings) {
            b(ThemeSystem, x, 140, 116);
            b(ThemeDark, x + 128, 140, 104);
            b(ThemeLight, x + 244, 140, 104);
            b(Destination, x, 249, 148);
            b(Rescan, x, 340, 210);
            b(Update, x, 422, 170);
        }
    }
    float y = h - bottom;
    if (mini_) {
        b(NowShow, 16, 12, w - 32, 38);
        b(Previous, 16, 64, 64);
        b(Play, 90, 64, 76);
        b(Next, 176, 64, 64);
        b(Mini, w - 122, 64, 106);
        b(Topmost, w - 122, 110, 106);
        place(seek_, 14, 158, w - 28, 24);
        ShowWindow(volume_, SW_HIDE);
    } else if (nowTrack_) {
        b(NowShow, side + 82, y + 12, std::max(130.f, (w - side) * .31f - 82), 30);
        b(Favorite, side + 82, y + 63, 100, 25);
        float center = side + (w - side) * .53f;
        b(Shuffle, center - 180, y + 15, 90, 34);
        b(Previous, center - 78, y + 15, 48, 34);
        b(Play, center - 20, y + 10, 58, 44);
        b(Next, center + 48, y + 15, 48, 34);
        b(Repeat, center + 106, y + 15, 80, 34);
        place(seek_, center - 160, y + 62, 330, 22);
        place(volume_, w - 160, y + 16, 130, 26);
        b(QueueShow, w - 162, y + 54, 132, 30);
    } else {
        ShowWindow(seek_, SW_HIDE);
        ShowWindow(volume_, SW_HIDE);
    }
    InvalidateRect(window_, nullptr, TRUE);
}
void App::fill(D2D1_RECT_F r, D2D1_COLOR_F c, float radius) {
    ComPtr<ID2D1SolidColorBrush> b;
    target_->CreateSolidColorBrush(c, &b);
    if (radius)
        target_->FillRoundedRectangle(D2D1::RoundedRect(r, radius, radius), b.Get());
    else
        target_->FillRectangle(r, b.Get());
}
void App::text(std::wstring_view value, D2D1_RECT_F r, int size, D2D1_COLOR_F c, bool bold) {
    if (value.empty())
        return;
    int key = size * 2 + (bold ? 1 : 0);
    auto &format = textFormats_[key];
    if (!format) {
        write_->CreateTextFormat(
            L"Yu Gothic UI", nullptr, bold ? DWRITE_FONT_WEIGHT_SEMI_BOLD : DWRITE_FONT_WEIGHT_NORMAL,
            DWRITE_FONT_STYLE_NORMAL, DWRITE_FONT_STRETCH_NORMAL, (float)size, L"ja-jp", &format);
        format->SetWordWrapping(DWRITE_WORD_WRAPPING_NO_WRAP);
        DWRITE_TRIMMING trim{DWRITE_TRIMMING_GRANULARITY_CHARACTER, 0, 0};
        ComPtr<IDWriteInlineObject> ellipsis;
        write_->CreateEllipsisTrimmingSign(format.Get(), &ellipsis);
        format->SetTrimming(&trim, ellipsis.Get());
    }
    ComPtr<ID2D1SolidColorBrush> brush;
    target_->CreateSolidColorBrush(c, &brush);
    target_->DrawTextW(value.data(), (UINT32)value.size(), format.Get(), r, brush.Get(),
                       D2D1_DRAW_TEXT_OPTIONS_CLIP);
}
void App::cover(const Track &t, D2D1_RECT_F r) {
    if (!t.art.empty())
        try {
            auto it = artwork_.find(t.art);
            if (it == artwork_.end()) {
                if (artwork_.size() > 24)
                    artwork_.clear();
                ComPtr<IWICBitmapDecoder> decoder;
                check(wic_->CreateDecoderFromFilename(wide(t.art).c_str(), nullptr, GENERIC_READ,
                                                      WICDecodeMetadataCacheOnLoad, &decoder),
                      "Artwork");
                ComPtr<IWICBitmapFrameDecode> frame;
                check(decoder->GetFrame(0, &frame), "Artwork frame");
                ComPtr<IWICFormatConverter> convert;
                check(wic_->CreateFormatConverter(&convert), "Artwork converter");
                check(convert->Initialize(frame.Get(), GUID_WICPixelFormat32bppPBGRA, WICBitmapDitherTypeNone,
                                          nullptr, 0, WICBitmapPaletteTypeCustom),
                      "Artwork pixels");
                ComPtr<ID2D1Bitmap> bitmap;
                check(target_->CreateBitmapFromWicBitmap(convert.Get(), &bitmap), "Artwork bitmap");
                it = artwork_.emplace(t.art, std::move(bitmap)).first;
            }
            auto size = it->second->GetSize();
            float edge = std::min(size.width, size.height);
            auto source = D2D1::RectF((size.width - edge) / 2, (size.height - edge) / 2,
                                      (size.width + edge) / 2, (size.height + edge) / 2);
            target_->DrawBitmap(it->second.Get(), r, 1, D2D1_BITMAP_INTERPOLATION_MODE_LINEAR, source);
            return;
        } catch (...) {
        }
    fill(r, color(dark_ ? 0x252f28 : 0xe0e7dc), 6);
    float cx = (r.left + r.right) / 2, cy = (r.top + r.bottom) / 2, s = (r.right - r.left) * .22f;
    ComPtr<ID2D1SolidColorBrush> b;
    target_->CreateSolidColorBrush(color(accent(dark_), .8f), &b);
    target_->DrawLine({cx, cy + s * .4f}, {cx, cy - s}, b.Get(), std::max(2.f, s * .1f));
    target_->DrawLine({cx, cy - s}, {cx + s * .7f, cy - s * 1.2f}, b.Get(), std::max(2.f, s * .1f));
    target_->FillEllipse(D2D1::Ellipse({cx - s * .22f, cy + s * .5f}, s * .34f, s * .23f), b.Get());
}
void App::paint() {
    PAINTSTRUCT ps;
    BeginPaint(window_, &ps);
    RECT cr;
    GetClientRect(window_, &cr);
    float w = dip(cr.right), h = dip(cr.bottom), x = 224, cw = w - x - 30;
    if (!target_)
        check(d2d_->CreateHwndRenderTarget(
                  D2D1::RenderTargetProperties(),
                  D2D1::HwndRenderTargetProperties(window_, D2D1::SizeU(cr.right, cr.bottom)), &target_),
              "Window renderer");
    target_->SetDpi((float)dpi_, (float)dpi_);
    target_->BeginDraw();
    target_->Clear(color(bg(dark_)));
    if (!mini_) {
        fill({0, 0, 194, h}, color(panel(dark_)));
        text(L"ToneKeep", {27, 27, 180, 65}, 24, color(fg(dark_)), true);
        text(L"ミュージック", {28, 80, 180, 101}, 11, color(muted(dark_)), true);
        text(L"ツール", {28, 390, 180, 411}, 11, color(muted(dark_)), true);
        text(title_, {x, 25, w - 290, 69}, 28, color(fg(dark_)), true);
        if (screen_ == Screen::Pitch) {
            if (pitchTrack_) {
                cover(*pitchTrack_, {x, 143, x + 86, 229});
                text(wide(pitchTrack_->title), {x + 108, 154, w - 40, 183}, 20, color(fg(dark_)), true);
                text(wide(pitchTrack_->artist), {x + 108, 189, w - 40, 214}, 14, color(muted(dark_)));
                float left = x, top = 255, right = w - 42, height = 42;
                fill({left, top - 8, right, top + height + 8}, color(panel(dark_)), 6);
                if (!wave_.empty()) {
                    ComPtr<ID2D1SolidColorBrush> b;
                    target_->CreateSolidColorBrush(color(accent(dark_)), &b);
                    for (size_t i = 0; i < wave_.size(); i += 2) {
                        float xx = left + 6 + (right - left - 12) * (float)i / (float)wave_.size();
                        float v = std::max(1.f, wave_[i] * height * .5f);
                        target_->DrawLine({xx, top + height / 2 - v}, {xx, top + height / 2 + v}, b.Get(),
                                          1.2f);
                    }
                }
                int semitones = (int)SendMessageW(key_, TBM_GETPOS, 0, 0);
                auto label = (semitones > 0 ? L"+" : L"") + std::to_wstring(semitones) + L" 半音";
                text(label, {std::min(w - 134, x + 620), 330, w - 30, 366}, 22, color(accent(dark_)), true);
                text(timeText(previewStart_), {x, 308, x + 90, 330}, 12, color(muted(dark_)));
            } else
                text(L"音源を選ぶ", {x, 175, w - 40, 210}, 20, color(muted(dark_)));
        } else if (screen_ == Screen::Now && nowTrack_) {
            float edge = std::min({cw * .43f, h - 280, 380.f});
            edge = std::max(160.f, edge);
            cover(*nowTrack_, {x, 134, x + edge, 134 + edge});
            float tx = x + edge + 36;
            text(wide(nowTrack_->title), {tx, 151, w - 30, 192}, 28, color(fg(dark_)), true);
            text(wide(nowTrack_->artist), {tx, 204, w - 30, 238}, 18, color(muted(dark_)));
            text(wide(nowTrack_->album), {tx, 248, w - 30, 279}, 14, color(muted(dark_)));
            auto info = wide(nowTrack_->codec) + L"  ·  " + std::to_wstring(nowTrack_->rate) + L" Hz  ·  " +
                        std::to_wstring(nowTrack_->channels) + L" ch";
            text(info, {tx, 295, w - 30, 320}, 12, color(muted(dark_)));
        } else if (screen_ == Screen::Settings) {
            text(L"外観", {x, 101, w - 30, 129}, 16, color(fg(dark_)), true);
            text(L"保存先", {x, 201, w - 30, 229}, 16, color(fg(dark_)), true);
            text(wide(store_.setting("destination", utf8((dataDir() / L"Music").wstring()))),
                 {x + 169, 254, w - 30, 288}, 13, color(muted(dark_)));
            text(L"ライブラリ", {x, 301, w - 30, 330}, 16, color(fg(dark_)), true);
            text(L"音源取得エンジン", {x, 384, w - 30, 414}, 16, color(fg(dark_)), true);
            text(L"検索語とURLは選択した配信元へ送信されます。", {x, 488, w - 30, 514}, 12,
                 color(muted(dark_)));
            text(L"音声の解析・再生・キー変更は端末内で処理します。", {x, 514, w - 30, 540}, 12,
                 color(muted(dark_)));
            text(L"ToneKeep 0.1.0  ·  GPL-3.0-or-later  ·  署名なし", {x, h - 159, w - 30, h - 132}, 12,
                 color(muted(dark_)));
        }
        if (!notice_.empty())
            text(wide(notice_),
                 {x, h - (nowTrack_ ? 100.f : 0.f) - 30, w - 30, h - (nowTrack_ ? 100.f : 0.f) - 6}, 12,
                 color(accent(dark_)));
        if (libraryScreen(screen_) && tracks_.empty() &&
            !(screen_ == Screen::Playlists && !playlists_.empty()))
            text(L"曲を追加", {x + 20, 207, w - 50, 246}, 22, color(muted(dark_)));
        if (screen_ == Screen::Search && results_.empty())
            text(searching_ ? L"検索中…" : L"YouTube / SoundCloud", {x + 10, 196, w - 40, 233}, 20,
                 color(muted(dark_)));
    }
    if (!mini_ && nowTrack_)
        fill({194, h - 100, w, h}, color(panel(dark_)));
    if (nowTrack_ && !mini_) {
        cover(*nowTrack_, {212, h - 80, 264, h - 28});
        text(wide(nowTrack_->artist), {284, h - 57, 194 + (w - 194) * .31f, h - 34}, 12, color(muted(dark_)));
        auto snap = audio_->snapshot();
        text(timeText(snap.position), {w * .5f, h - 27, w * .5f + 58, h - 6}, 11, color(muted(dark_)));
        text(timeText(nowTrack_->duration), {w - 256, h - 27, w - 189, h - 6}, 11, color(muted(dark_)));
    }
    HRESULT result = target_->EndDraw();
    if (result == D2DERR_RECREATE_TARGET) {
        target_.Reset();
        artwork_.clear();
    }
    EndPaint(window_, &ps);
    if (firstPaint_) {
        firstPaint_ = false;
        wchar_t report[32768]{};
        DWORD length = GetEnvironmentVariableW(L"TONEKEEP_STARTUP_REPORT", report, 32768);
        if (length && length < 32768)
            try {
                atomicWrite(report, Json{{"main_to_first_paint_ms", GetTickCount64() - appStartTick},
                                         {"dpi", dpi_},
                                         {"tracks", store_.count()}}
                                        .dump());
            } catch (...) {
            }
    }
}
void App::drawButton(DRAWITEMSTRUCT *item) {
    if (item->CtlID == 19) {
        FillRect(item->hDC, &item->rcItem, backgroundBrush_);
        if (item->itemID != (UINT)-1) {
            int n = (int)SendMessageW(lyricList_, LB_GETTEXTLEN, item->itemID, 0);
            std::wstring value((size_t)std::max(0, n) + 1, L'\0');
            SendMessageW(lyricList_, LB_GETTEXT, item->itemID, (LPARAM)value.data());
            SetBkMode(item->hDC, TRANSPARENT);
            SetTextColor(item->hDC, rgb((int)item->itemID == activeLyric_ ? fg(dark_) : muted(dark_)));
            auto old =
                SelectObject(item->hDC, (int)item->itemID == activeLyric_ ? lyricBoldFont_ : lyricFont_);
            auto r = item->rcItem;
            r.left += px(2);
            DrawTextW(item->hDC, value.c_str(), -1, &r, DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS);
            if (item->itemState & ODS_FOCUS)
                DrawFocusRect(item->hDC, &r);
            SelectObject(item->hDC, old);
        }
        return;
    }

    int id = (int)item->CtlID;
    bool nav = id >= NavBase && id < NavBase + 12, selectedNav = nav && (int)screen_ == id - NavBase;
    bool active = selectedNav || (id == Shuffle && shuffle_) || (id == Repeat && repeat_ > 0) ||
                  (id == Favorite && nowTrack_ && nowTrack_->favorite) ||
                  (id == ThemeSystem && theme_ == "system") || (id == ThemeDark && theme_ == "dark") ||
                  (id == ThemeLight && theme_ == "light");
    bool primary = id == Play || id == Export || id == Save || id == SearchGo;
    unsigned background = nav ? panel(dark_) : bg(dark_);
    if (active)
        background = dark_ ? 0x2b372d : 0xdde7d8;
    if (primary)
        background = accent(dark_);
    if (item->itemState & ODS_SELECTED)
        background = dark_ ? 0x53694f : 0xc3d4bb;
    auto brush = CreateSolidBrush(rgb(background));
    FillRect(item->hDC, &item->rcItem, brush);
    DeleteObject(brush);
    SetBkMode(item->hDC, TRANSPARENT);
    SetTextColor(item->hDC,
                 rgb(primary ? (dark_ ? 0x172318 : 0xffffff) : (active ? accent(dark_) : fg(dark_))));
    auto old = SelectObject(item->hDC, (active || primary || id == NowShow) ? boldFont_ : font_);
    auto r = item->rcItem;
    r.left += px(nav ? 42.f : 10.f);
    r.right -= px(8);
    auto label = windowText(item->hwndItem);
    if (nav) {
        int x = px(22), y = (r.top + r.bottom) / 2, u = px(7);
        auto pen = CreatePen(PS_SOLID, std::max(1, px(1.2f)), GetTextColor(item->hDC));
        auto oldPen = SelectObject(item->hDC, pen);
        auto oldBrush = SelectObject(item->hDC, GetStockObject(HOLLOW_BRUSH));
        auto line = [&](int a, int b, int c, int d) {
            MoveToEx(item->hDC, x + a, y + b, nullptr);
            LineTo(item->hDC, x + c, y + d);
        };
        switch (id - NavBase) {
        case 0:
            Rectangle(item->hDC, x - u, y - u, x + u, y + u);
            line(-u / 2, 0, u / 2, 0);
            line(0, -u / 2, 0, u / 2);
            break;
        case 1:
            Ellipse(item->hDC, x - u, y - u, x + u, y + u);
            line(0, -u / 2, 0, 0);
            line(0, 0, u / 2, u / 3);
            break;
        case 2:
            Rectangle(item->hDC, x - u, y - u, x + u, y + u);
            Ellipse(item->hDC, x - u / 2, y - u / 2, x + u / 2, y + u / 2);
            break;
        case 3:
            Ellipse(item->hDC, x - u / 2, y - u, x + u / 2, y);
            Arc(item->hDC, x - u, y - u / 3, x + u, y + u, x - u, y + u, x + u, y + u);
            break;
        case 4:
            line(u / 2, -u, u / 2, u / 2);
            line(u / 2, -u, -u / 3, -u / 2);
            Ellipse(item->hDC, x - u / 2, y + u / 4, x + u / 2, y + u);
            break;
        case 5: {
            POINT pts[] = {{x, y + u},         {x - u, y},     {x - u, y - u / 2},
                           {x - u / 2, y - u}, {x, y - u / 2}, {x + u / 2, y - u},
                           {x + u, y - u / 2}, {x + u, y},     {x, y + u}};
            Polyline(item->hDC, pts, 9);
            break;
        }
        case 6:
        case 9:
            for (int i = -1; i <= 1; ++i) {
                line(-u, i * u / 2, u, i * u / 2);
            }
            break;
        case 7:
            Ellipse(item->hDC, x - u, y - u, x + u / 2, y + u / 2);
            line(u / 3, u / 3, u, u);
            break;
        case 8:
            line(-u, -u / 2, u, -u / 2);
            line(-u, u / 2, u, u / 2);
            line(-u / 3, -u, -u / 3, 0);
            line(u / 3, 0, u / 3, u);
            break;
        default:
            Ellipse(item->hDC, x - u, y - u, x + u, y + u);
            Ellipse(item->hDC, x - u / 3, y - u / 3, x + u / 3, y + u / 3);
            break;
        }
        SelectObject(item->hDC, oldPen);
        SelectObject(item->hDC, oldBrush);
        DeleteObject(pen);
    }
    if (id == Previous || id == Next || id == Play) {
        int cx = (r.left + r.right) / 2, cy = (r.top + r.bottom) / 2;
        auto b = CreateSolidBrush(GetTextColor(item->hDC));
        auto p = CreatePen(PS_SOLID, px(2), GetTextColor(item->hDC));
        auto ob = SelectObject(item->hDC, b), op = SelectObject(item->hDC, p);
        if (id == Play && audio_ && audio_->snapshot().playing) {
            Rectangle(item->hDC, cx - px(6), cy - px(7), cx - px(2), cy + px(7));
            Rectangle(item->hDC, cx + px(3), cy - px(7), cx + px(7), cy + px(7));
        } else {
            int dir = id == Previous ? -1 : 1;
            POINT pts[3] = {
                {cx - dir * px(5), cy - px(7)}, {cx - dir * px(5), cy + px(7)}, {cx + dir * px(7), cy}};
            Polygon(item->hDC, pts, 3);
            if (id != Play) {
                MoveToEx(item->hDC, cx + dir * px(9), cy - px(7), nullptr);
                LineTo(item->hDC, cx + dir * px(9), cy + px(7));
            }
        }
        SelectObject(item->hDC, ob);
        SelectObject(item->hDC, op);
        DeleteObject(b);
        DeleteObject(p);
    } else
        DrawTextW(item->hDC, label.c_str(), -1, &r,
                  DT_SINGLELINE | DT_VCENTER | DT_END_ELLIPSIS | (nav ? DT_LEFT : DT_CENTER));
    if (item->itemState & ODS_FOCUS) {
        auto focus = item->rcItem;
        InflateRect(&focus, -px(3), -px(3));
        DrawFocusRect(item->hDC, &focus);
    }
    SelectObject(item->hDC, old);
}
std::vector<int> App::selected() const {
    std::vector<int> v;
    int i = -1;
    while ((i = ListView_GetNextItem(list_, i, LVNI_SELECTED)) != -1)
        v.push_back(i);
    return v;
}
void App::requestArtwork(int first, int last) {
    std::lock_guard lock(artworkMutex_);
    for (int i = std::max(0, first); i <= last && (size_t)i < tracks_.size(); ++i) {
        auto &path = tracks_[(size_t)i].art;
        if (!path.empty() && !artworkIndexes_.contains(path) && artworkPending_.insert(path).second)
            artworkRequests_.push_back(path);
    }
    artworkWake_.notify_all();
}
std::optional<Track> App::selectedTrack() const {
    auto v = selected();
    if (v.empty() || (size_t)v.front() >= tracks_.size())
        return {};
    return tracks_[(size_t)v.front()];
}
void App::post(std::function<void()> f) {
    {
        std::lock_guard lock(mailboxMutex_);
        mailbox_.push_back(std::move(f));
    }
    PostMessageW(window_, WM_RESULT, 0, 0);
}
void App::drainMailbox() {
    std::deque<std::function<void()>> pending;
    {
        std::lock_guard lock(mailboxMutex_);
        pending.swap(mailbox_);
    }
    for (auto &f : pending)
        if (!closing_)
            f();
}
std::vector<fs::path> App::openFiles(bool folder, const wchar_t *filter, bool multiple) {
    ComPtr<IFileOpenDialog> dialog;
    check(CoCreateInstance(CLSID_FileOpenDialog, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&dialog)),
          "File selection");
    DWORD options;
    dialog->GetOptions(&options);
    dialog->SetOptions(options | FOS_FORCEFILESYSTEM | (folder ? FOS_PICKFOLDERS : 0) |
                       (multiple ? FOS_ALLOWMULTISELECT : 0));
    COMDLG_FILTERSPEC audio[] = {
        {L"音声ファイル", L"*.flac;*.wav;*.mp3;*.m4a;*.aac;*.opus;*.ogg;*.wma;*.aiff;*.mp4;*.webm"},
        {L"すべてのファイル", L"*.*"}};
    COMDLG_FILTERSPEC custom[] = {{L"ファイル", filter ? filter : L"*.*"}};
    if (!folder) {
        if (filter)
            dialog->SetFileTypes(1, custom);
        else
            dialog->SetFileTypes(2, audio);
    }
    if (FAILED(dialog->Show(window_)))
        return {};
    ComPtr<IShellItemArray> items;
    check(dialog->GetResults(&items), "Selected files");
    DWORD count;
    items->GetCount(&count);
    std::vector<fs::path> result;
    for (DWORD i = 0; i < count; ++i) {
        ComPtr<IShellItem> item;
        items->GetItemAt(i, &item);
        PWSTR value = nullptr;
        if (SUCCEEDED(item->GetDisplayName(SIGDN_FILESYSPATH, &value))) {
            result.emplace_back(value);
            CoTaskMemFree(value);
        }
    }
    return result;
}
std::optional<fs::path> App::saveFile(const wchar_t *ext, const wchar_t *filter) {
    ComPtr<IFileSaveDialog> d;
    check(CoCreateInstance(CLSID_FileSaveDialog, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&d)),
          "Save file");
    d->SetDefaultExtension(ext);
    COMDLG_FILTERSPEC f[] = {{L"ファイル", filter}};
    d->SetFileTypes(1, f);
    if (FAILED(d->Show(window_)))
        return {};
    ComPtr<IShellItem> item;
    d->GetResult(&item);
    PWSTR p = nullptr;
    check(item->GetDisplayName(SIGDN_FILESYSPATH, &p), "Save path");
    fs::path result(p);
    CoTaskMemFree(p);
    return result;
}
std::optional<std::wstring> App::prompt(const wchar_t *title, const wchar_t *label,
                                        const std::wstring &value) {
    struct State {
        HWND edit{};
        bool accepted = false, done = false;
    };
    State state;
    WNDCLASSW wc{};
    wc.hInstance = instance_;
    wc.lpszClassName = L"ToneKeep.EditDialog";
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    wc.hbrBackground = (HBRUSH)(COLOR_WINDOW + 1);
    wc.lpfnWndProc = [](HWND h, UINT m, WPARAM w, LPARAM l) -> LRESULT {
        auto s = (State *)GetWindowLongPtrW(h, GWLP_USERDATA);
        if (m == WM_NCCREATE) {
            s = (State *)((CREATESTRUCTW *)l)->lpCreateParams;
            SetWindowLongPtrW(h, GWLP_USERDATA, (LONG_PTR)s);
        }
        if (s) {
            if (m == WM_COMMAND && (LOWORD(w) == IDOK || LOWORD(w) == IDCANCEL)) {
                s->accepted = LOWORD(w) == IDOK;
                s->done = true;
                return 0;
            }
            if (m == WM_CLOSE) {
                s->done = true;
                return 0;
            }
        }
        return DefWindowProcW(h, m, w, l);
    };
    RegisterClassW(&wc);
    RECT owner;
    GetWindowRect(window_, &owner);
    int width = px(500), height = px(190);
    auto h = CreateWindowExW(WS_EX_DLGMODALFRAME, wc.lpszClassName, title, WS_CAPTION | WS_SYSMENU,
                             owner.left + (owner.right - owner.left - width) / 2,
                             owner.top + (owner.bottom - owner.top - height) / 2, width, height, window_,
                             nullptr, instance_, &state);
    auto labelH = CreateWindowExW(0, L"STATIC", label, WS_CHILD | WS_VISIBLE, px(20), px(15), px(450), px(24),
                                  h, nullptr, instance_, nullptr);
    state.edit = CreateWindowExW(WS_EX_CLIENTEDGE, L"EDIT", value.c_str(),
                                 WS_CHILD | WS_VISIBLE | WS_TABSTOP | ES_AUTOHSCROLL, px(20), px(48), px(442),
                                 px(30), h, nullptr, instance_, nullptr);
    auto ok = CreateWindowExW(0, L"BUTTON", L"保存", WS_CHILD | WS_VISIBLE | WS_TABSTOP | BS_DEFPUSHBUTTON,
                              px(260), px(100), px(95), px(30), h, (HMENU)IDOK, instance_, nullptr);
    auto cancel = CreateWindowExW(0, L"BUTTON", L"キャンセル", WS_CHILD | WS_VISIBLE | WS_TABSTOP, px(365),
                                  px(100), px(98), px(30), h, (HMENU)IDCANCEL, instance_, nullptr);
    for (auto c : {labelH, state.edit, ok, cancel})
        SendMessageW(c, WM_SETFONT, (WPARAM)font_, TRUE);
    SendMessageW(state.edit, EM_SETLIMITTEXT, 4096, 0);
    EnableWindow(window_, FALSE);
    ShowWindow(h, SW_SHOW);
    SetFocus(state.edit);
    SendMessageW(state.edit, EM_SETSEL, 0, -1);
    MSG msg{};
    while (!state.done && GetMessageW(&msg, nullptr, 0, 0) > 0) {
        if (msg.message == WM_KEYDOWN && msg.wParam == VK_RETURN) {
            state.accepted = true;
            break;
        }
        if (msg.message == WM_KEYDOWN && msg.wParam == VK_ESCAPE)
            break;
        if (!IsDialogMessageW(h, &msg)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }
    auto text = windowText(state.edit);
    DestroyWindow(h);
    EnableWindow(window_, TRUE);
    SetForegroundWindow(window_);
    if (state.accepted)
        return text;
    return {};
}
void App::importFiles(bool folder) {
    for (auto &p : openFiles(folder)) {
        if (folder)
            store_.addFolder(p);
        store_.enqueue("import", utf8(p.wstring()), utf8(p.filename().wstring()));
    }
    jobs_->wake();
    notice_ = "ライブラリへ登録しています";
    refresh(false);
}
void App::playTrack(const Track &t, bool replace) {
    if (!fs::is_regular_file(wide(t.path)))
        throw std::runtime_error("元ファイルが見つかりません。フォルダーを再確認してください。");
    if (previewing_)
        restoreOriginal();
    if (replace) {
        queue_.clear();
        for (auto &track : tracks_)
            queue_.push_back(track.id);
    }
    if (std::find(queue_.begin(), queue_.end(), t.id) == queue_.end())
        queue_.push_back(t.id);
    if (replace || queuePosition_ < 0 || (size_t)queuePosition_ >= queue_.size() ||
        queue_[(size_t)queuePosition_] != t.id)
        queuePosition_ = (int)(std::find(queue_.begin(), queue_.end(), t.id) - queue_.begin());
    studioPlaying_ = false;
    nowTrack_ = t;
    lyrics_ = parseLrc(t.lyrics);
    audio_->play(t);
    displayedTrackSerial_ = audio_->snapshot().trackSerial;
    nextQueueSerial_ = 0;
    store_.played(t.id);
    layout();
    SetWindowTextW(buttons_[NowShow], wide(t.title).c_str());
    updatePlayback();
}
void App::playSelected() {
    if (auto t = selectedTrack())
        playTrack(*t, true);
}
void App::next(int direction) {
    if (queue_.empty())
        return;
    int index = queuePosition_ >= 0 && (size_t)queuePosition_ < queue_.size() ? queuePosition_ : 0;
    if (direction < 0 && audio_->snapshot().position > 3) {
        audio_->seek(0);
        return;
    }
    if (shuffle_ && queue_.size() > 1) {
        std::mt19937 random((unsigned)GetTickCount64());
        int old = index;
        do {
            index = (int)(random() % queue_.size());
        } while (index == old);
    } else
        index += (direction > 0 ? 1 : -1);
    if (index < 0)
        index = (int)queue_.size() - 1;
    if (index >= (int)queue_.size()) {
        if (repeat_ == 1)
            index = 0;
        else {
            audio_->pause();
            updatePlayback();
            return;
        }
    }
    if (auto t = store_.track(queue_[(size_t)index])) {
        queuePosition_ = index;
        playTrack(*t);
    }
}
void App::updatePlayback() {
    if (!audio_)
        return;
    auto snap = audio_->snapshot();
    if (snap.trackSerial != displayedTrackSerial_ && !snap.track.path.empty()) {
        if (!previewing_ && !studioPlaying_ && snap.track.id) {
            nowTrack_ = store_.track(snap.track.id).value_or(snap.track);
            lyrics_ = parseLrc(nowTrack_->lyrics);
            if (nextQueuePosition_ >= 0 && (size_t)nextQueuePosition_ < queue_.size() &&
                queue_[(size_t)nextQueuePosition_] == snap.track.id)
                queuePosition_ = nextQueuePosition_;
            else {
                auto i = std::find(queue_.begin(), queue_.end(), snap.track.id);
                queuePosition_ = i == queue_.end() ? -1 : (int)(i - queue_.begin());
            }
            if (snap.playing)
                store_.played(snap.track.id);
            nextQueueSerial_ = 0;
            layout();
        }
        displayedTrackSerial_ = snap.trackSerial;
    }
    if (!previewing_ && !studioPlaying_ && nowTrack_) {
        if (nextQueueSerial_ != snap.trackSerial) {
            nextQueueSerial_ = snap.trackSerial;
            nextQueuePosition_ = -1;
            if (repeat_ == 2)
                nextQueuePosition_ = queuePosition_;
            else if (shuffle_ && queue_.size() > 1) {
                std::mt19937 random((unsigned)GetTickCount64());
                do {
                    nextQueuePosition_ = (int)(random() % queue_.size());
                } while (nextQueuePosition_ == queuePosition_);
            } else if (queuePosition_ >= 0 && (size_t)(queuePosition_ + 1) < queue_.size())
                nextQueuePosition_ = queuePosition_ + 1;
            else if (repeat_ == 1 && !queue_.empty())
                nextQueuePosition_ = 0;
        }
        std::optional<Track> following;
        if (nextQueuePosition_ >= 0 && (size_t)nextQueuePosition_ < queue_.size())
            following = store_.track(queue_[(size_t)nextQueuePosition_]);
        audio_->setNext(following, snap.trackSerial);
    } else
        audio_->setNext({}, snap.trackSerial);

    if (nowTrack_ && displayedLyrics_ != nowTrack_->lyrics) {
        displayedLyrics_ = nowTrack_->lyrics;
        SendMessageW(lyricList_, LB_RESETCONTENT, 0, 0);
        if (!lyrics_.empty()) {
            for (auto &line : lyrics_)
                SendMessageW(lyricList_, LB_ADDSTRING, 0, (LPARAM)wide(line.text).c_str());
        } else {
            std::wistringstream lines(wide(displayedLyrics_));
            std::wstring line;
            while (std::getline(lines, line))
                SendMessageW(lyricList_, LB_ADDSTRING, 0, (LPARAM)line.c_str());
        }
        activeLyric_ = -2;
    }
    int active = -1;
    for (size_t i = 0; i < lyrics_.size(); ++i)
        if (lyrics_[i].seconds <= snap.position)
            active = (int)i;
    if (active != activeLyric_) {
        activeLyric_ = active;
        if (active >= 0) {
            SendMessageW(lyricList_, LB_SETCURSEL, active, 0);
            SendMessageW(lyricList_, LB_SETTOPINDEX, std::max(0, active - 1), 0);
        }
        InvalidateRect(lyricList_, nullptr, FALSE);
    }
    if (system_)
        system_->playback(snap, nowTrack_ ? &*nowTrack_ : nullptr);
    if (!snap.error.empty())
        notice_ = snap.error;
    SetWindowTextW(buttons_[Play], snap.playing ? L"一時停止" : L"再生");
    if (nowTrack_)
        SetWindowTextW(buttons_[NowShow], wide(nowTrack_->title).c_str());
    if (nowTrack_ && nowTrack_->duration > 0 && GetCapture() != seek_)
        SendMessageW(seek_, TBM_SETPOS, TRUE,
                     (LPARAM)std::clamp((int)(snap.position / nowTrack_->duration * 10000), 0, 10000));
    if (snap.playing)
        SetTimer(window_, 1, 150, nullptr);
    else
        KillTimer(window_, 1);
    for (int id : {Play, Favorite, Shuffle, Repeat})
        InvalidateRect(buttons_[id], nullptr, FALSE);
    RECT r;
    GetClientRect(window_, &r);
    r.top = std::max<LONG>(0, r.bottom - px(100));
    InvalidateRect(window_, &r, FALSE);
    if (screen_ == Screen::Now)
        InvalidateRect(window_, nullptr, FALSE);
}
void App::selectPitch(const Track &t) {
    if (previewing_)
        restoreOriginal();
    pitchTrack_ = t;
    processedPreview_.reset();
    wave_.clear();
    previewStart_ = 0;
    waveWorker_.request_stop();
    if (waveWorker_.joinable())
        waveWorker_.join();
    navigate(Screen::Pitch);
    auto path = t.path;
    waveWorker_ = std::jthread([this, t, path](std::stop_token stop) {
        try {
            auto file = dataDir() / L"waveforms" /
                        (wide(std::to_string(t.id) + "-" + std::to_string(t.modified)) + L".json");
            std::vector<float> values;
            if (fs::is_regular_file(file))
                values = Json::parse(readFile(file)).get<std::vector<float>>();
            else {
                values = waveform(t, stop);
                requireActive(stop);
                atomicWrite(file, Json(values).dump());
            }
            post([this, path, values = std::move(values)] {
                if (pitchTrack_ && pitchTrack_->path == path) {
                    wave_ = values;
                    InvalidateRect(window_, nullptr, FALSE);
                }
            });
        } catch (const std::exception &e) {
            if (!stop.stop_requested())
                post([this, error = std::string(e.what())] {
                    notice_ = error;
                    InvalidateRect(window_, nullptr, FALSE);
                });
        }
    });
}
void App::startPreview() {
    if (!pitchTrack_)
        return;
    previewWorker_.request_stop();
    if (previewWorker_.joinable())
        previewWorker_.join();
    uint64_t generation = ++previewGeneration_;
    auto t = *pitchTrack_;
    Pitch p{(int)SendMessageW(key_, TBM_GETPOS, 0, 0),
            SendMessageW(formants_, BM_GETCHECK, 0, 0) == BST_CHECKED, "wav"};
    double start = previewStart_;
    notice_ = "試聴音源を作成中…";
    InvalidateRect(window_, nullptr, FALSE);
    previewWorker_ = std::jthread([this, t, p, start, generation](std::stop_token stop) {
        try {
            auto cache = dataDir() / L"previews" /
                         wide(std::to_string(t.id) + "-" + std::to_string(t.modified) + "-" +
                              std::to_string(p.semitones) + (p.formants ? "-f" : "-n") + "-" +
                              std::to_string((int)(start * 1000)));
            fs::create_directories(cache);
            auto output = cache / L"audio.wav";
            if (!fs::is_regular_file(output) || !fs::is_regular_file(cache / L"ready.json")) {
                try {
                    renderPitch(wide(t.path), cache, p, stop, [](double, std::string_view) {}, start);
                    requireActive(stop);
                    atomicWrite(cache / L"ready.json",
                                Json{{"bytes", fs::file_size(output)}, {"sha256", sha256(output)}}.dump());
                    std::error_code cleanup;
                    fs::remove(cache / L"pitched.wav", cleanup);
                } catch (...) {
                    std::error_code ec;
                    fs::remove_all(cache, ec);
                    throw;
                }
            }
            auto receipt = Json::parse(readFile(cache / L"ready.json"));
            if (receipt.value("sha256", std::string{}) != sha256(output))
                throw std::runtime_error(
                    "試聴キャッシュを確認できません。設定を変更して再試行してください。");
            auto processed = probe(output, stop);
            processed.title = t.title + " [試聴]";
            processed.artist = t.artist;
            processed.art = t.art;
            requireActive(stop);
            post([this, processed, generation] {
                if (generation != previewGeneration_)
                    return;
                if (!previewing_)
                    originalBeforePreview_ = nowTrack_;
                double offset = 0;
                auto playing = audio_->snapshot();
                if (previewing_)
                    offset = playing.position;
                else if (pitchTrack_ && playing.track.path == pitchTrack_->path)
                    offset = std::max(0., playing.position - previewStart_);
                if (offset >= processed.duration)
                    offset = 0;
                studioPlaying_ = true;
                processedPreview_ = processed;
                previewing_ = true;
                nowTrack_ = processed;
                audio_->play(processed, offset);
                layout();
                SetWindowTextW(buttons_[Original], L"原音 A");
                notice_ = "試聴中";
                updatePlayback();
            });
        } catch (const std::exception &e) {
            if (!stop.stop_requested())
                post([this, error = std::string(e.what()), generation] {
                    if (generation == previewGeneration_) {
                        notice_ = error;
                        InvalidateRect(window_, nullptr, FALSE);
                    }
                });
        }
    });
}
void App::restoreOriginal() {
    previewWorker_.request_stop();
    ++previewGeneration_;
    if (!previewing_)
        return;
    double offset = audio_->snapshot().position;
    previewing_ = false;
    studioPlaying_ = true;
    if (pitchTrack_) {
        nowTrack_ = pitchTrack_;
        audio_->play(*pitchTrack_, previewStart_ + offset);
    } else if (originalBeforePreview_) {
        nowTrack_ = originalBeforePreview_;
        audio_->play(*originalBeforePreview_);
    }
    originalBeforePreview_.reset();
    notice_ = "原音";
    SetWindowTextW(buttons_[Original], processedPreview_ ? L"加工音 B" : L"原音 A/B");
    updatePlayback();
}
void App::enqueuePitch() {
    if (!pitchTrack_)
        return;
    static const char *formats[] = {"flac", "wav", "mp3", "m4a", "opus", "ogg"};
    int selected = formatIndex_;
    if (selected < 0 || selected > 5)
        return;
    int semitones = (int)SendMessageW(key_, TBM_GETPOS, 0, 0);
    bool formants = SendMessageW(formants_, BM_GETCHECK, 0, 0) == BST_CHECKED;
    Json options = {{"semitones", semitones}, {"formants", formants}, {"format", formats[selected]}};
    store_.setSetting("format", std::to_string(selected));
    auto label = pitchTrack_->title + " [" + (semitones >= 0 ? std::string("+") : "") +
                 std::to_string(semitones) + "]";
    store_.enqueue("pitch", pitchTrack_->path, label, options);
    jobs_->wake();
    notice_ = "処理一覧に追加しました";
    InvalidateRect(window_, nullptr, FALSE);
}
void App::beginSearch() {
    auto q = utf8(windowText(query_));
    if (q.empty())
        return;
    searchWorker_.request_stop();
    if (searchWorker_.joinable())
        searchWorker_.join();
    auto generation = ++searchGeneration_;
    searching_ = true;
    results_.clear();
    notice_.clear();
    refresh(false);
    bool sc = soundcloud_;
    if (q.starts_with("sc:")) {
        sc = true;
        q.erase(0, 3);
    }
    bool playlist = q.find("list=") != std::string::npos || q.find("/sets/") != std::string::npos;
    searchWorker_ = std::jthread([this, q, sc, playlist, generation](std::stop_token stop) {
        try {
            auto cache = dataDir() / L"search";
            fs::create_directories(cache);
            auto key = std::to_string(std::hash<std::string>{}((sc ? "sc:" : "yt:") + q));
            auto path = cache / (wide(key) + L".json");
            std::vector<SearchResult> found;
            bool cached =
                fs::is_regular_file(path) &&
                fs::file_time_type::clock::now() - fs::last_write_time(path) < std::chrono::minutes(15);
            if (cached) {
                for (auto &v : Json::parse(readFile(path)))
                    found.push_back({v["title"], v["artist"], v["url"], v["id"], v["site"], v["duration"]});
            } else {
                found = search(q, sc, playlist, stop);
                Json data = Json::array();
                for (auto &t : found)
                    data.push_back({{"title", t.title},
                                    {"artist", t.artist},
                                    {"url", t.url},
                                    {"id", t.id},
                                    {"site", t.site},
                                    {"duration", t.duration}});
                requireActive(stop);
                atomicWrite(path, data.dump());
            }
            requireActive(stop);
            post([this, generation, found = std::move(found)] {
                if (generation != searchGeneration_)
                    return;
                searching_ = false;
                results_ = found;
                notice_ = std::to_string(results_.size()) + "件";
                refresh(false);
            });
        } catch (const std::exception &e) {
            if (!stop.stop_requested())
                post([this, generation, error = std::string(e.what())] {
                    if (generation != searchGeneration_)
                        return;
                    searching_ = false;
                    notice_ = error;
                    refresh(false);
                });
        }
    });
}
void App::saveSelected() {
    auto selectedRows = selected();
    if (selectedRows.empty() && !results_.empty())
        selectedRows.push_back(0);
    auto group = guid();
    for (int i : selectedRows)
        if ((size_t)i < results_.size()) {
            auto &r = results_[(size_t)i];
            store_.enqueue("download", r.url, r.title, Json::object(), group);
        }
    jobs_->wake();
    notice_ = "処理一覧に追加しました";
    InvalidateRect(window_, nullptr, FALSE);
}
void App::editMetadata(Track t) {
    auto title = prompt(L"曲の情報", L"曲名", wide(t.title));
    if (!title)
        return;
    auto artist = prompt(L"曲の情報", L"アーティスト", wide(t.artist));
    if (!artist)
        return;
    auto album = prompt(L"曲の情報", L"アルバム", wide(t.album));
    if (!album)
        return;
    t.title = utf8(*title);
    t.artist = utf8(*artist);
    t.album = utf8(*album);
    store_.edit(t);
    if (nowTrack_ && nowTrack_->id == t.id)
        nowTrack_ = t;
    refresh();
}
void App::command(int id) {
    if (id >= NavBase && id <= NavBase + 9) {
        navigate((Screen)(id - NavBase));
        return;
    }
    if (id == NavBase + 11) {
        navigate(Screen::Settings);
        return;
    }
    switch (id) {
    case 12: {
        auto menu = CreatePopupMenu();
        int i = 0;
        for (auto name : {L"標準", L"アーティスト → アルバム", L"アルバム → 曲名", L"再生時間", L"再生回数"})
            AppendMenuW(menu, MF_STRING | (sortIndex_ == i ? MF_CHECKED : 0), 710 + i++, name);
        RECT r;
        GetWindowRect(sort_, &r);
        int item = TrackPopupMenu(menu, TPM_RETURNCMD, r.left, r.bottom, 0, window_, nullptr);
        DestroyMenu(menu);
        if (item >= 710 && item <= 714) {
            sortIndex_ = item - 710;
            SetWindowTextW(sort_, sortIndex_ == 0   ? L"並び順 · 標準"
                                  : sortIndex_ == 1 ? L"アーティスト順"
                                  : sortIndex_ == 2 ? L"アルバム順"
                                  : sortIndex_ == 3 ? L"再生時間順"
                                                    : L"再生回数順");
            refresh();
        }
        break;
    }
    case 13: {
        auto menu = CreatePopupMenu();
        static const wchar_t *labels[] = {L"FLAC · 24bit",  L"WAV · 24bit",    L"MP3 · 320kbps",
                                          L"AAC · 256kbps", L"Opus · 192kbps", L"Vorbis · 品質8"};
        for (int i = 0; i < 6; ++i)
            AppendMenuW(menu, MF_STRING | (formatIndex_ == i ? MF_CHECKED : 0), 720 + i, labels[i]);
        RECT r;
        GetWindowRect(format_, &r);
        int item = TrackPopupMenu(menu, TPM_RETURNCMD, r.left, r.bottom, 0, window_, nullptr);
        DestroyMenu(menu);
        if (item >= 720 && item <= 725) {
            formatIndex_ = item - 720;
            SetWindowTextW(format_, labels[formatIndex_]);
        }
        break;
    }
    case 700:
        soundcloud_ = !soundcloud_;
        SetWindowTextW(buttons_[700], soundcloud_ ? L"SoundCloud" : L"YouTube");
        break;
    case AddFiles:
        importFiles();
        break;
    case AddFolder:
        importFiles(true);
        break;
    case SearchGo:
        beginSearch();
        break;
    case Save:
        saveSelected();
        break;
    case ChoosePitch: {
        auto files = openFiles(false, nullptr, false);
        if (!files.empty()) {
            auto t = store_.trackByPath(files[0]);
            if (t)
                selectPitch(*t);
            else {
                store_.enqueue("import", utf8(files[0].wstring()), utf8(files[0].filename().wstring()));
                pendingPitch_ = utf8(files[0].wstring());
                jobs_->wake();
                notice_ = "音源を読み込んでいます…";
                InvalidateRect(window_, nullptr, FALSE);
            }
        }
        break;
    }
    case Preview:
        startPreview();
        break;
    case Original:
        studioPlaying_ = true;
        if (previewing_)
            restoreOriginal();
        else if (processedPreview_ && pitchTrack_) {
            auto current = audio_->snapshot();
            double offset =
                current.track.path == pitchTrack_->path ? std::max(0., current.position - previewStart_) : 0;
            if (offset >= processedPreview_->duration) {
                previewStart_ = current.position;
                startPreview();
            } else {
                previewing_ = true;
                nowTrack_ = processedPreview_;
                audio_->play(*processedPreview_, offset);
                notice_ = "加工音";
                SetWindowTextW(buttons_[Original], L"原音 A");
                updatePlayback();
            }
        } else if (pitchTrack_) {
            nowTrack_ = pitchTrack_;
            audio_->play(*pitchTrack_, previewStart_);
            notice_ = "原音";
            layout();
            updatePlayback();
        }
        break;
    case 15:
        processedPreview_.reset();
        if (previewing_)
            startPreview();
        break;
    case Export:
        enqueuePitch();
        break;
    case Play:
        if (nowTrack_) {
            if (audio_->snapshot().track.path.empty())
                audio_->play(*nowTrack_);
            else
                audio_->toggle();
        } else if (!tracks_.empty())
            playTrack(tracks_[0], true);
        updatePlayback();
        break;
    case Previous:
        next(-1);
        break;
    case Next:
        next();
        break;
    case Stop:
        audio_->stop();
        updatePlayback();
        break;
    case Shuffle:
        shuffle_ = !shuffle_;
        nextQueueSerial_ = 0;
        updatePlayback();
        InvalidateRect(buttons_[Shuffle], nullptr, FALSE);
        break;
    case Repeat:
        repeat_ = (repeat_ + 1) % 3;
        nextQueueSerial_ = 0;
        updatePlayback();
        SetWindowTextW(buttons_[Repeat], repeat_ == 2 ? L"1曲リピート" : L"リピート");
        InvalidateRect(buttons_[Repeat], nullptr, FALSE);
        break;
    case Favorite:
        if (nowTrack_ && nowTrack_->id) {
            nowTrack_->favorite = !nowTrack_->favorite;
            store_.favorite(nowTrack_->id, nowTrack_->favorite);
            refresh();
            InvalidateRect(buttons_[Favorite], nullptr, FALSE);
        }
        break;
    case NowShow:
        if (nowTrack_)
            navigate(Screen::Now);
        break;
    case QueueShow:
        navigate(Screen::Queue);
        break;
    case Destination: {
        auto paths = openFiles(true, nullptr, false);
        if (!paths.empty()) {
            store_.setSetting("destination", utf8(paths[0].wstring()));
            InvalidateRect(window_, nullptr, FALSE);
        }
        break;
    }
    case ThemeSystem:
    case ThemeDark:
    case ThemeLight:
        theme_ = id == ThemeSystem ? "system" : id == ThemeDark ? "dark" : "light";
        store_.setSetting("theme", theme_);
        applyTheme();
        break;
    case Rescan:
        for (auto &p : store_.folders())
            store_.enqueue("import", utf8(p.wstring()), utf8(p.filename().wstring()));
        jobs_->wake();
        notice_ = "フォルダーを確認しています";
        InvalidateRect(window_, nullptr, FALSE);
        break;
    case Update: {
        if (searching_) {
            notice_ = "検索が終わってから更新してください。";
            break;
        }
        searchWorker_.request_stop();
        if (searchWorker_.joinable())
            searchWorker_.join();
        notice_ = "更新を確認しています…";
        InvalidateRect(window_, nullptr, FALSE);
        searchWorker_ = std::jthread([this](std::stop_token stop) {
            try {
                auto version = updateDownloader(stop);
                post([this, version] {
                    notice_ = "yt-dlp " + version;
                    InvalidateRect(window_, nullptr, FALSE);
                });
            } catch (const std::exception &e) {
                if (!stop.stop_requested())
                    post([this, error = std::string(e.what())] {
                        notice_ = error;
                        InvalidateRect(window_, nullptr, FALSE);
                    });
            }
        });
        break;
    }
    case Retry:
        for (int i : selected())
            if ((size_t)i < tasks_.size())
                store_.retry(tasks_[(size_t)i].id);
        jobs_->wake();
        refresh();
        break;
    case Cancel:
        if (screen_ == Screen::Search) {
            searchWorker_.request_stop();
            ++searchGeneration_;
            searching_ = false;
            notice_ = "中止しました";
            refresh(false);
        } else {
            for (int i : selected())
                if ((size_t)i < tasks_.size())
                    jobs_->cancel(tasks_[(size_t)i].id);
            refresh();
        }
        break;
    case CancelAll:
        jobs_->cancelAll();
        refresh();
        break;
    case PlaylistNew:
        if (auto name = prompt(L"プレイリスト", L"名前")) {
            playlist_ = store_.createPlaylist(utf8(*name));
            store_.setSetting("playlist", std::to_string(playlist_));
            navigate(Screen::Playlists);
        }
        break;
    case PlaylistImport: {
        auto paths = openFiles(false, L"*.m3u8;*.m3u", false);
        if (!paths.empty()) {
            if (!playlist_)
                playlist_ = store_.createPlaylist(utf8(paths[0].stem().wstring()));
            store_.importM3u(paths[0], playlist_);
            refresh();
        }
        break;
    }
    case PlaylistExport:
        if (playlist_)
            if (auto path = saveFile(L"m3u8", L"*.m3u8"))
                store_.exportM3u(*path, playlist_);
        break;
    case Mini:
        if (!mini_) {
            GetWindowRect(window_, &restoreRect_);
            mini_ = true;
            SetWindowPos(window_, nullptr, 0, 0, px(430), px(240), SWP_NOMOVE | SWP_NOZORDER);
        } else {
            mini_ = false;
            SetWindowPos(window_, nullptr, restoreRect_.left, restoreRect_.top,
                         restoreRect_.right - restoreRect_.left, restoreRect_.bottom - restoreRect_.top,
                         SWP_NOZORDER);
        }
        SetWindowTextW(buttons_[Mini], mini_ ? L"元に戻す" : L"小さく表示");
        layout();
        break;
    case Topmost: {
        bool on = !(GetWindowLongPtrW(window_, GWL_EXSTYLE) & WS_EX_TOPMOST);
        SetWindowPos(window_, on ? HWND_TOPMOST : HWND_NOTOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE);
        break;
    }
    case RemoveTrack:
        for (int i : selected())
            if ((size_t)i < tracks_.size())
                store_.remove(tracks_[(size_t)i].id);
        refresh();
        break;
    case EditTrack:
        if (auto t = selectedTrack())
            editMetadata(*t);
        break;
    case Reveal:
        if (auto t = selectedTrack()) {
            PIDLIST_ABSOLUTE item = ILCreateFromPathW(wide(t->path).c_str());
            if (item) {
                SHOpenFolderAndSelectItems(item, 0, nullptr, 0);
                ILFree(item);
            }
        }
        break;
    case ArtSet:
        if (auto t = selectedTrack()) {
            auto paths = openFiles(false, L"*.jpg;*.jpeg;*.png;*.webp;*.bmp", false);
            if (!paths.empty()) {
                auto destination = dataDir() / L"artwork" / (wide(guid()) + paths[0].extension().wstring());
                fs::create_directories(destination.parent_path());
                fs::copy_file(paths[0], destination);
                t->art = utf8(destination.wstring());
                store_.edit(*t);
                if (nowTrack_ && nowTrack_->id == t->id)
                    nowTrack_ = t;
                artwork_.clear();
                refresh();
            }
        }
        break;
    case LyricsSet:
        if (auto t = selectedTrack()) {
            auto paths = openFiles(false, L"*.lrc;*.txt", false);
            if (!paths.empty()) {
                t->lyrics = readFile(paths[0], 1024 * 1024);
                wide(t->lyrics);
                store_.edit(*t);
                if (nowTrack_ && nowTrack_->id == t->id) {
                    nowTrack_ = t;
                    lyrics_ = parseLrc(t->lyrics);
                }
                refresh();
            }
        }
        break;
    case QueueRemove: {
        nextQueueSerial_ = 0;
        auto rows = selected();
        for (auto it = rows.rbegin(); it != rows.rend(); ++it)
            if ((size_t)*it < queue_.size())
                queue_.erase(queue_.begin() + *it);
        refresh();
        break;
    }
    case QueueUp:
    case QueueDown: {
        nextQueueSerial_ = 0;
        auto v = selected();
        if (v.empty())
            break;
        int from = v[0], to = from + (id == QueueUp ? -1 : 1);
        if (screen_ == Screen::Jobs) {
            if ((size_t)from < tasks_.size())
                store_.moveJob(tasks_[(size_t)from].id, id == QueueUp ? -1 : 1);
            refresh();
        } else if (to >= 0 && (size_t)to < queue_.size()) {
            std::swap(queue_[(size_t)from], queue_[(size_t)to]);
            refresh();
            ListView_SetItemState(list_, to, LVIS_SELECTED, LVIS_SELECTED);
        }
        break;
    }
    case PlaylistAdd: {
        auto t = selectedTrack();
        if (!t)
            break;
        auto menu = CreatePopupMenu();
        auto lists = store_.playlists();
        int i = 0;
        for (auto &[key, name] : lists)
            AppendMenuW(menu, MF_STRING, 10000 + i++, wide(name).c_str());
        POINT p;
        GetCursorPos(&p);
        int result = TrackPopupMenu(menu, TPM_RETURNCMD | TPM_RIGHTBUTTON, p.x, p.y, 0, window_, nullptr);
        DestroyMenu(menu);
        if (result >= 10000 && (size_t)(result - 10000) < lists.size())
            for (int row : selected())
                if ((size_t)row < tracks_.size())
                    store_.addToPlaylist(lists[(size_t)(result - 10000)].first, tracks_[(size_t)row].id);
        break;
    }
    case 600:
        nextQueueSerial_ = 0;
        if (auto t = selectedTrack()) {
            auto index = std::clamp(queuePosition_ + 1, 0, (int)queue_.size());
            queue_.insert(queue_.begin() + index, t->id);
            notice_ = "次に再生します";
        }
        break;
    case 601:
        if (auto t = selectedTrack()) {
            store_.favorite(t->id, !t->favorite);
            refresh();
        }
        break;
    case 602:
        playlist_ = 0;
        navigate(Screen::Playlists);
        break;
    case 603:
        if (playlist_) {
            for (auto i : selected())
                if ((size_t)i < tracks_.size())
                    store_.removeFromPlaylist(playlist_, tracks_[(size_t)i].id);
            refresh();
        }
        break;
    case 604:
        if (auto t = selectedTrack())
            selectPitch(*t);
        break;
    case 605:
        if (auto t = selectedTrack()) {
            std::wstring warning = L"ごみ箱へ移動しますか？\n\n" + wide(t->title) +
                                   L"\n元の音声ファイルがライブラリの保存場所からなくなります。";
            if (MessageBoxW(window_, warning.c_str(), L"ファイルの削除",
                            MB_YESNO | MB_ICONWARNING | MB_DEFBUTTON2) == IDYES) {
                if (nowTrack_ && nowTrack_->id == t->id)
                    audio_->stop();
                auto path = wide(t->path);
                path.push_back(L'\0');
                SHFILEOPSTRUCTW op{};
                op.hwnd = window_;
                op.wFunc = FO_DELETE;
                op.pFrom = path.c_str();
                op.fFlags = FOF_ALLOWUNDO | FOF_NOCONFIRMATION;
                if (SHFileOperationW(&op) == 0 && !op.fAnyOperationsAborted)
                    store_.remove(t->id);
                refresh();
            }
        }
        break;
    }
}
void App::contextMenu(POINT p) {
    auto menu = CreatePopupMenu();
    if (screen_ == Screen::Jobs) {
        AppendMenuW(menu, MF_STRING, Retry, L"再試行");
        AppendMenuW(menu, MF_STRING, Cancel, L"中止");
        AppendMenuW(menu, MF_STRING, QueueUp, L"先に処理");
        AppendMenuW(menu, MF_STRING, QueueDown, L"後に処理");
    } else if (screen_ == Screen::Search)
        AppendMenuW(menu, MF_STRING, Save, L"保存");
    else if (screen_ == Screen::Playlists && !playlist_)
        AppendMenuW(menu, MF_STRING, PlaylistNew, L"新しいプレイリスト");
    else {
        AppendMenuW(menu, MF_STRING, Play, L"再生");
        AppendMenuW(menu, MF_STRING, 600, L"次に再生");
        AppendMenuW(menu, MF_STRING, 601, L"お気に入りを切り替え");
        AppendMenuW(menu, MF_STRING, PlaylistAdd, L"プレイリストに追加");
        AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
        AppendMenuW(menu, MF_STRING, 604, L"キー変更");
        AppendMenuW(menu, MF_STRING, EditTrack, L"曲の情報を編集");
        AppendMenuW(menu, MF_STRING, ArtSet, L"アルバムアートを設定");
        AppendMenuW(menu, MF_STRING, LyricsSet, L"歌詞を読み込む");
        AppendMenuW(menu, MF_STRING, Reveal, L"エクスプローラーで表示");
        if (screen_ == Screen::Queue) {
            AppendMenuW(menu, MF_STRING, QueueUp, L"上へ");
            AppendMenuW(menu, MF_STRING, QueueDown, L"下へ");
            AppendMenuW(menu, MF_STRING, QueueRemove, L"キューから外す");
        }
        if (screen_ == Screen::Playlists) {
            AppendMenuW(menu, MF_STRING, 603, L"プレイリストから外す");
            AppendMenuW(menu, MF_STRING, 602, L"プレイリスト一覧に戻る");
        }
        AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
        AppendMenuW(menu, MF_STRING, RemoveTrack, L"ライブラリから登録解除");
        AppendMenuW(menu, MF_STRING, 605, L"ファイルをごみ箱へ移動…");
    }
    if (p.x == -1) {
        RECT r;
        GetWindowRect(list_, &r);
        p = {r.left + px(30), r.top + px(60)};
    }
    int id = TrackPopupMenu(menu, TPM_RETURNCMD | TPM_RIGHTBUTTON, p.x, p.y, 0, window_, nullptr);
    DestroyMenu(menu);
    if (id == Play)
        playSelected();
    else if (id)
        command(id);
}
LRESULT CALLBACK App::windowProc(HWND h, UINT m, WPARAM w, LPARAM l) {
    auto app = (App *)GetWindowLongPtrW(h, GWLP_USERDATA);
    if (m == WM_NCCREATE) {
        app = (App *)((CREATESTRUCTW *)l)->lpCreateParams;
        app->window_ = h;
        SetWindowLongPtrW(h, GWLP_USERDATA, (LONG_PTR)app);
    }
    if (app)
        try {
            return app->message(m, w, l);
        } catch (const std::exception &e) {
            app->notice_ = e.what();
            InvalidateRect(h, nullptr, FALSE);
            if (m == WM_CREATE)
                return -1;
            return 0;
        }
    return DefWindowProcW(h, m, w, l);
}
LRESULT App::message(UINT m, WPARAM w, LPARAM l) {
    switch (m) {
    case WM_COPYDATA: {
        auto data = (COPYDATASTRUCT *)l;
        if (!data || data->dwData != 0x544b4950 || data->cbData > 65536 || !data->lpData)
            return FALSE;
        auto paths = Json::parse(std::string_view((char *)data->lpData, data->cbData));
        if (!paths.is_array())
            return FALSE;
        for (auto &item : paths)
            if (item.is_string()) {
                auto value = item.get<std::string>();
                if (value.find('\0') != std::string::npos)
                    continue;
                auto path = fs::path(wide(value));
                if (fs::is_directory(path)) {
                    store_.addFolder(path);
                    store_.enqueue("import", value, utf8(path.filename().wstring()));
                } else if (fs::is_regular_file(path) && audioFile(path))
                    store_.enqueue("import", value, utf8(path.filename().wstring()));
            }
        jobs_->wake();
        return TRUE;
    }
    case WM_CREATE:
        initialize();
        return 0;
    case WM_ERASEBKGND:
        return 1;
    case WM_PAINT:
        paint();
        return 0;
    case WM_SIZE:
        if (target_) {
            target_->Resize(D2D1::SizeU(LOWORD(l), HIWORD(l)));
        }
        if (audio_)
            layout();
        return 0;
    case WM_GETMINMAXINFO: {
        auto mm = (MINMAXINFO *)l;
        mm->ptMinTrackSize = {px(mini_ ? 400.f : 940.f), px(mini_ ? 230.f : 680.f)};
        return 0;
    }
    case WM_DPICHANGED:
        dpi_ = HIWORD(w);
        {
            auto r = (RECT *)l;
            SetWindowPos(window_, nullptr, r->left, r->top, r->right - r->left, r->bottom - r->top,
                         SWP_NOZORDER | SWP_NOACTIVATE);
        }
        applyTheme();
        layout();
        return 0;
    case WM_SETTINGCHANGE:
        if (theme_ == "system")
            applyTheme();
        return 0;
    case WM_MEASUREITEM:
        if (((MEASUREITEMSTRUCT *)l)->CtlID == 19) {
            ((MEASUREITEMSTRUCT *)l)->itemHeight = px(42);
            return TRUE;
        }
        break;
    case WM_DRAWITEM:
        drawButton((DRAWITEMSTRUCT *)l);
        return TRUE;
    case WM_CTLCOLORSTATIC:
    case WM_CTLCOLOREDIT:
    case WM_CTLCOLORLISTBOX: {
        auto dc = (HDC)w;
        SetTextColor(dc, rgb(fg(dark_)));
        SetBkColor(dc, rgb(bg(dark_)));
        return (LRESULT)backgroundBrush_;
    }
    case WM_COMMAND: {
        int id = LOWORD(w), notify = HIWORD(w);
        if (id == 19 && notify == LBN_SELCHANGE) {
            int i = (int)SendMessageW(lyricList_, LB_GETCURSEL, 0, 0);
            if (i >= 0 && (size_t)i < lyrics_.size()) {
                audio_->seek(lyrics_[(size_t)i].seconds);
                updatePlayback();
            }
            return 0;
        }
        if (id == 11 && notify == EN_CHANGE && libraryScreen(screen_)) {
            KillTimer(window_, 4);
            SetTimer(window_, 4, 160, nullptr);
        } else if (id == 12 && notify == CBN_SELCHANGE) {
            sortIndex_ = (int)SendMessageW(sort_, CB_GETCURSEL, 0, 0);
            refresh();
        } else if (notify == BN_CLICKED)
            command(id);
        return 0;
    }
    case WM_HSCROLL: {
        auto control = (HWND)l;
        int code = LOWORD(w);
        if (control == seek_ && nowTrack_ && (code == TB_ENDTRACK || code == TB_THUMBPOSITION)) {
            audio_->seek((double)SendMessageW(seek_, TBM_GETPOS, 0, 0) / 10000 * nowTrack_->duration);
            updatePlayback();
        } else if (control == volume_)
            audio_->volume((float)SendMessageW(volume_, TBM_GETPOS, 0, 0) / 100);
        else if (control == key_) {
            processedPreview_.reset();
            InvalidateRect(window_, nullptr, FALSE);
            if (previewing_) {
                previewWorker_.request_stop();
                ++previewGeneration_;
                KillTimer(window_, 5);
                SetTimer(window_, 5, 280, nullptr);
            }
        }
        return 0;
    }
    case WM_NOTIFY: {
        auto hdr = (NMHDR *)l;
        if (hdr->hwndFrom == list_) {
            if (hdr->code == LVN_GETDISPINFOW) {
                auto d = (NMLVDISPINFOW *)l;
                int row = d->item.iItem, col = d->item.iSubItem;
                std::wstring v;
                if (row < 0)
                    return 0;
                if (screen_ == Screen::Search && (size_t)row < results_.size()) {
                    auto &r = results_[(size_t)row];
                    if (col == 0)
                        v = wide(r.title);
                    if (col == 1)
                        v = wide(r.artist);
                    if (col == 2)
                        v = timeText(r.duration);
                    if (col == 3)
                        v = wide(r.site);
                } else if (screen_ == Screen::Jobs && (size_t)row < tasks_.size()) {
                    auto &t = tasks_[(size_t)row];
                    if (col == 0)
                        v = t.kind == "pitch" ? L"キー変更" : t.kind == "import" ? L"登録" : L"保存";
                    if (col == 1)
                        v = wide(t.title);
                    if (col == 2)
                        v = jobState(t);
                    if (col == 3)
                        v = t.progress >= 0 ? std::to_wstring((int)(t.progress * 100)) + L"%" : L"—";
                } else if (screen_ == Screen::Playlists && !playlist_ && (size_t)row < playlists_.size()) {
                    if (col == 0)
                        v = wide(playlists_[(size_t)row].second);
                } else if ((size_t)row < tracks_.size()) {
                    auto &t = tracks_[(size_t)row];
                    if (col == 0)
                        v = (t.favorite ? L"·  " : L"") + wide(t.title);
                    if (col == 1)
                        v = wide(t.artist);
                    if (col == 2)
                        v = wide(t.album);
                    if (col == 3)
                        v = timeText(t.duration);
                    if (col == 4)
                        v = wide(t.codec);
                }
                if (albumsGrid_ && (size_t)row < tracks_.size()) {
                    auto &t = tracks_[(size_t)row];
                    if (d->item.mask & LVIF_IMAGE) {
                        auto it = artworkIndexes_.find(t.art);
                        d->item.iImage = it == artworkIndexes_.end() ? 0 : it->second;
                    }
                    if (col == 0)
                        v = wide(t.title) + L"\n" + wide(t.artist);
                }
                if (d->item.mask & LVIF_TEXT)
                    wcsncpy_s(d->item.pszText, d->item.cchTextMax, v.c_str(), _TRUNCATE);
                return 0;
            }
            if (hdr->code == NM_DBLCLK) {
                if (screen_ == Screen::Search)
                    saveSelected();
                else if (screen_ == Screen::Playlists && !playlist_) {
                    auto rows = selected();
                    if (!rows.empty() && (size_t)rows[0] < playlists_.size()) {
                        playlist_ = playlists_[(size_t)rows[0]].first;
                        store_.setSetting("playlist", std::to_string(playlist_));
                        navigate(Screen::Playlists);
                    }
                } else if (screen_ == Screen::Albums || screen_ == Screen::Artists) {
                    if (auto t = selectedTrack()) {
                        auto filter = screen_ == Screen::Albums
                                          ? Json{{"kind", "album"}, {"name", t->album}, {"artist", t->artist}}
                                          : Json{{"kind", "artist"}, {"name", t->artist}};
                        navigate(Screen::Songs);
                        groupFilter_ = filter.dump();
                        refresh();
                    }
                } else if (screen_ != Screen::Jobs)
                    playSelected();
                return 0;
            }
            if (hdr->code == LVN_ODCACHEHINT && albumsGrid_) {
                auto hint = (NMLVCACHEHINT *)l;
                requestArtwork(hint->iFrom, hint->iTo);
                return 0;
            }
            if (hdr->code == LVN_KEYDOWN) {
                auto k = (NMLVKEYDOWN *)l;
                if (k->wVKey == VK_RETURN) {
                    if (screen_ == Screen::Search)
                        saveSelected();
                    else
                        playSelected();
                }
                return 0;
            }
        }
        if (hdr->hwndFrom == ListView_GetHeader(list_) && hdr->code == NM_CUSTOMDRAW) {
            auto c = (NMCUSTOMDRAW *)l;
            if (c->dwDrawStage == CDDS_PREPAINT)
                return CDRF_NOTIFYITEMDRAW;
            if (c->dwDrawStage == CDDS_ITEMPREPAINT) {
                FillRect(c->hdc, &c->rc, backgroundBrush_);
                wchar_t textBuffer[100];
                HDITEMW item{};
                item.mask = HDI_TEXT;
                item.pszText = textBuffer;
                item.cchTextMax = 100;
                Header_GetItem(hdr->hwndFrom, (int)c->dwItemSpec, &item);
                SetBkMode(c->hdc, TRANSPARENT);
                SetTextColor(c->hdc, rgb(muted(dark_)));
                SelectObject(c->hdc, smallFont_);
                auto r = c->rc;
                r.left += px(7);
                DrawTextW(c->hdc, textBuffer, -1, &r, DT_SINGLELINE | DT_VCENTER);
                return CDRF_SKIPDEFAULT;
            }
        }
        break;
    }
    case WM_CONTEXTMENU:
        if ((HWND)w == list_)
            contextMenu({GET_X_LPARAM(l), GET_Y_LPARAM(l)});
        return 0;
    case WM_DROPFILES: {
        HDROP drop = (HDROP)w;
        UINT count = DragQueryFileW(drop, 0xffffffff, nullptr, 0);
        for (UINT i = 0; i < count; ++i) {
            UINT n = DragQueryFileW(drop, i, nullptr, 0);
            std::wstring p((size_t)n + 1, L'\0');
            DragQueryFileW(drop, i, p.data(), n + 1);
            p.resize(n);
            if (fs::is_directory(p))
                store_.addFolder(p);
            store_.enqueue("import", utf8(p), utf8(fs::path(p).filename().wstring()));
        }
        DragFinish(drop);
        jobs_->wake();
        return 0;
    }
    case WM_LBUTTONDOWN:
        if (screen_ == Screen::Pitch && pitchTrack_) {
            float x = dip(GET_X_LPARAM(l)), y = dip(GET_Y_LPARAM(l));
            RECT r;
            GetClientRect(window_, &r);
            if (y >= 245 && y <= 305 && x >= 224 && x <= dip(r.right) - 42) {
                if (previewing_)
                    restoreOriginal();
                processedPreview_.reset();
                previewStart_ = std::clamp((x - 224) / (dip(r.right) - 266) * pitchTrack_->duration, 0.,
                                           std::max(0., pitchTrack_->duration - .1));
                InvalidateRect(window_, nullptr, FALSE);
            }
        }
        return 0;
    case WM_TIMER:
        if (w == 1)
            updatePlayback();
        else if (w == 2) {
            static int saveEvery = 0;
            if (++saveEvery >= 5 && nowTrack_ && !previewing_) {
                saveEvery = 0;
                auto snap = audio_->snapshot();
                if (snap.playing) {
                    store_.setSetting("track", std::to_string(nowTrack_->id));
                    store_.setSetting("position", std::to_string(snap.position));
                }
            }
        } else if (w == 3) {
            KillTimer(window_, 3);
            refresh();
        } else if (w == 4) {
            KillTimer(window_, 4);
            refresh();
        } else if (w == 5) {
            KillTimer(window_, 5);
            startPreview();
        }
        return 0;
    case WM_REFRESH:
        if (!pendingPitch_.empty()) {
            if (auto t = store_.trackByPath(wide(pendingPitch_))) {
                pendingPitch_.clear();
                selectPitch(*t);
            }
        }
        if (system_)
            system_->jobs(store_.jobs());
        SetTimer(window_, 3, 200, nullptr);
        return 0;
    case WM_RESULT:
        drainMailbox();
        return 0;
    case WM_AUDIO:
        if ((uint64_t)l != audio_->snapshot().generation)
            return 0;
        if (w) {
            if (previewing_) {
                restoreOriginal();
                audio_->pause();
            } else if (studioPlaying_)
                audio_->pause();
            else if (repeat_ == 2 && nowTrack_)
                playTrack(*nowTrack_);
            else
                next();
        }
        updatePlayback();
        return 0;
    case WM_SYSTEM_ACTION:
        switch ((SystemAction)w) {
        case SystemAction::Play:
            if (!audio_->snapshot().playing)
                command(Play);
            break;
        case SystemAction::Pause:
            audio_->pause();
            break;
        case SystemAction::Next:
            next();
            break;
        case SystemAction::Previous:
            next(-1);
            break;
        case SystemAction::Stop:
            command(Stop);
            break;
        case SystemAction::Seek:
            audio_->seek((double)l / 1000);
            break;
        case SystemAction::Show:
            ShowWindow(window_, SW_RESTORE);
            SetForegroundWindow(window_);
            break;
        case SystemAction::Exit:
            SendMessageW(window_, WM_CLOSE, 0, 0);
            break;
        }
        updatePlayback();
        return 0;
    case WM_TRAY_EVENT:
        if (system_)
            system_->trayEvent(l);
        return 0;
    case WM_APPCOMMAND:
        switch (GET_APPCOMMAND_LPARAM(l)) {
        case APPCOMMAND_MEDIA_PLAY_PAUSE:
            command(Play);
            return TRUE;
        case APPCOMMAND_MEDIA_NEXTTRACK:
            next();
            return TRUE;
        case APPCOMMAND_MEDIA_PREVIOUSTRACK:
            next(-1);
            return TRUE;
        case APPCOMMAND_MEDIA_STOP:
            command(Stop);
            return TRUE;
        }
        break;
    case WM_CLOSE: {
        closing_ = true;
        if (nowTrack_ && !previewing_) {
            store_.setSetting("track", std::to_string(nowTrack_->id));
            store_.setSetting("position", std::to_string(audio_->snapshot().position));
        }
        store_.setSetting("queue", Json(queue_).dump());
        store_.setSetting("volume", std::to_string(audio_->volume()));
        store_.setSetting("shuffle", shuffle_ ? "1" : "0");
        store_.setSetting("repeat", std::to_string(repeat_));
        DestroyWindow(window_);
        return 0;
    }
    case WM_DESTROY:
        PostQuitMessage(0);
        return 0;
    }
    return DefWindowProcW(window_, m, w, l);
}
int App::run(int show, const std::vector<std::wstring> &args) {
    auto instanceKey = L"ToneKeep.Instance." + std::to_wstring(std::hash<std::string>{}(pathKey(dataDir())));
    instanceMutex_.reset(CreateMutexW(nullptr, TRUE, (L"Local\\" + instanceKey).c_str()));
    if (!instanceMutex_)
        throw std::runtime_error("アプリの起動状態を確認できません。");
    if (GetLastError() == ERROR_ALREADY_EXISTS) {
        struct Find {
            std::wstring key;
            HWND window = nullptr;
        };
        Find found{instanceKey};
        for (int attempt = 0; attempt < 20 && !found.window; ++attempt) {
            EnumWindows(
                [](HWND h, LPARAM p) -> BOOL {
                    auto f = (Find *)p;
                    if (GetPropW(h, f->key.c_str())) {
                        f->window = h;
                        return FALSE;
                    }
                    return TRUE;
                },
                (LPARAM)&found);
            if (!found.window)
                Sleep(50);
        }
        if (found.window) {
            if (std::find(args.begin(), args.end(), L"--quit") != args.end()) {
                SendMessageW(found.window, WM_SYSTEM_ACTION, (WPARAM)SystemAction::Exit, 0);
                return 0;
            }
            Json paths = Json::array();
            for (auto &a : args)
                paths.push_back(utf8(a));
            auto body = paths.dump();
            COPYDATASTRUCT data{0x544b4950, (DWORD)body.size(), body.data()};
            DWORD_PTR result{};
            SendMessageTimeoutW(found.window, WM_COPYDATA, 0, (LPARAM)&data, SMTO_ABORTIFHUNG, 2000, &result);
            ShowWindow(found.window, SW_RESTORE);
            SetForegroundWindow(found.window);
        }
        return 0;
    }
    if (std::find(args.begin(), args.end(), L"--quit") != args.end())
        return 0;
    WNDCLASSEXW wc{sizeof(wc)};
    wc.style = CS_HREDRAW | CS_VREDRAW;
    wc.lpfnWndProc = windowProc;
    wc.hInstance = instance_;
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    wc.hIcon = LoadIconW(instance_, MAKEINTRESOURCEW(101));
    wc.hIconSm = wc.hIcon;
    wc.lpszClassName = L"ToneKeep.NativeMusic";
    if (!RegisterClassExW(&wc))
        throw std::runtime_error("ウィンドウを登録できません。");
    dpi_ = GetDpiForSystem();
    auto h = CreateWindowExW(WS_EX_ACCEPTFILES, wc.lpszClassName, L"ToneKeep",
                             WS_OVERLAPPEDWINDOW | WS_CLIPCHILDREN, CW_USEDEFAULT, CW_USEDEFAULT, px(1200),
                             px(800), nullptr, nullptr, instance_, this);
    if (!h)
        throw std::runtime_error("ToneKeepを起動できません。");
    SetPropW(window_, instanceKey.c_str(), (HANDLE)1);
    ShowWindow(window_, show);
    UpdateWindow(window_);
    for (auto &arg : args)
        if (fs::is_regular_file(arg) || fs::is_directory(arg)) {
            if (fs::is_directory(arg))
                store_.addFolder(arg);
            store_.enqueue("import", utf8(arg), utf8(fs::path(arg).filename().wstring()));
        }
    jobs_->wake();
    MSG msg{};
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        bool handled = false;
        if (msg.message == WM_KEYDOWN) {
            bool ctrl = GetKeyState(VK_CONTROL) & 0x8000;
            if (ctrl && msg.wParam == 'O') {
                importFiles();
                handled = true;
            } else if (ctrl && msg.wParam == 'F') {
                SetFocus(query_);
                handled = true;
            } else if (msg.wParam == VK_RETURN && msg.hwnd == query_ && screen_ == Screen::Search) {
                beginSearch();
                handled = true;
            } else if (msg.wParam == VK_SPACE && msg.hwnd != query_ && msg.hwnd != sort_ &&
                       msg.hwnd != format_ && GetClassLongPtrW(msg.hwnd, GCW_ATOM) != 32770) {
                command(Play);
                handled = true;
            } else if (ctrl && msg.wParam == VK_RIGHT) {
                next();
                handled = true;
            } else if (ctrl && msg.wParam == VK_LEFT) {
                next(-1);
                handled = true;
            }
        }
        if (!handled && !IsDialogMessageW(window_, &msg)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
    }
    return (int)msg.wParam;
}
} // namespace tk
