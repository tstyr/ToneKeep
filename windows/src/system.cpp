#include "system.hpp"
#include <map>
#include <shellapi.h>
#include <shlwapi.h>
#include <shobjidl.h>
#include <systemmediatransportcontrolsinterop.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Media.h>
#include <winrt/Windows.Storage.Streams.h>
namespace tk {
using namespace winrt::Windows::Media;
struct SystemIntegration::Impl {
    HWND window;
    SystemMediaTransportControls controls{nullptr};
    winrt::event_token buttonToken{}, seekToken{};
    ComPtr<ITaskbarList3> taskbar;
    NOTIFYICONDATAW tray{sizeof(NOTIFYICONDATAW)};
    std::map<int64_t, std::string> states;
    std::string displayed;
    ULONGLONG lastTimeline = 0;
    bool wasPlaying = false;
    explicit Impl(HWND h) : window(h) {
        if (SUCCEEDED(
                CoCreateInstance(CLSID_TaskbarList, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&taskbar))))
            taskbar->HrInit();
        tray.hWnd = h;
        tray.uID = 1;
        tray.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP;
        tray.uCallbackMessage = WM_TRAY_EVENT;
        tray.hIcon = LoadIconW(GetModuleHandleW(nullptr), MAKEINTRESOURCEW(101));
        if (!tray.hIcon)
            tray.hIcon = LoadIconW(nullptr, IDI_APPLICATION);
        wcscpy_s(tray.szTip, L"ToneKeep");
        Shell_NotifyIconW(NIM_ADD, &tray);
        tray.uVersion = NOTIFYICON_VERSION_4;
        Shell_NotifyIconW(NIM_SETVERSION, &tray);
        try {
            auto factory = winrt::get_activation_factory<SystemMediaTransportControls,
                                                         ISystemMediaTransportControlsInterop>();
            winrt::check_hresult(factory->GetForWindow(h, winrt::guid_of<SystemMediaTransportControls>(),
                                                       winrt::put_abi(controls)));
            controls.IsPlayEnabled(true);
            controls.IsPauseEnabled(true);
            controls.IsNextEnabled(true);
            controls.IsPreviousEnabled(true);
            controls.IsStopEnabled(true);
            buttonToken = controls.ButtonPressed(
                [h](auto const &, SystemMediaTransportControlsButtonPressedEventArgs const &args) {
                    SystemAction action;
                    switch (args.Button()) {
                    case SystemMediaTransportControlsButton::Play:
                        action = SystemAction::Play;
                        break;
                    case SystemMediaTransportControlsButton::Pause:
                        action = SystemAction::Pause;
                        break;
                    case SystemMediaTransportControlsButton::Next:
                        action = SystemAction::Next;
                        break;
                    case SystemMediaTransportControlsButton::Previous:
                        action = SystemAction::Previous;
                        break;
                    case SystemMediaTransportControlsButton::Stop:
                        action = SystemAction::Stop;
                        break;
                    default:
                        return;
                    }
                    PostMessageW(h, WM_SYSTEM_ACTION, (WPARAM)action, 0);
                });
            seekToken = controls.PlaybackPositionChangeRequested(
                [h](auto const &, PlaybackPositionChangeRequestedEventArgs const &args) {
                    PostMessageW(h, WM_SYSTEM_ACTION, (WPARAM)SystemAction::Seek,
                                 (LPARAM)(args.RequestedPlaybackPosition().count() / 10000));
                });
            controls.IsEnabled(false);
        } catch (const winrt::hresult_error &) {
            controls = nullptr;
        }
    }
    ~Impl() {
        if (controls)
            try {
                controls.ButtonPressed(buttonToken);
                controls.PlaybackPositionChangeRequested(seekToken);
                controls.IsEnabled(false);
            } catch (...) {
            }
        if (taskbar)
            taskbar->SetProgressState(window, TBPF_NOPROGRESS);
        Shell_NotifyIconW(NIM_DELETE, &tray);
    }
};
SystemIntegration::SystemIntegration(HWND h) : impl_(std::make_unique<Impl>(h)) {}
SystemIntegration::~SystemIntegration() = default;
void SystemIntegration::playback(const AudioSnapshot &snapshot, const Track *display) {
    auto &p = *impl_;
    if (!p.controls)
        return;
    try {
        p.controls.IsEnabled(display != nullptr);
        if (!display)
            return;
        auto identity = display->title + '\n' + display->artist + '\n' + display->album + '\n' + display->art;
        if (identity != p.displayed) {
            p.displayed = identity;
            auto updater = p.controls.DisplayUpdater();
            updater.ClearAll();
            updater.Type(MediaPlaybackType::Music);
            auto music = updater.MusicProperties();
            music.Title(wide(display->title));
            music.Artist(wide(display->artist));
            music.AlbumTitle(wide(display->album));
            if (!display->art.empty()) {
                wchar_t uri[32768]{};
                DWORD length = 32768;
                if (SUCCEEDED(UrlCreateFromPathW(wide(display->art).c_str(), uri, &length, 0)))
                    updater.Thumbnail(
                        winrt::Windows::Storage::Streams::RandomAccessStreamReference::CreateFromUri(
                            winrt::Windows::Foundation::Uri(uri)));
            }
            updater.Update();
            wcsncpy_s(p.tray.szTip, wide(display->title + " — " + display->artist).c_str(), _TRUNCATE);
            Shell_NotifyIconW(NIM_MODIFY, &p.tray);
        }
        p.controls.PlaybackStatus(snapshot.playing ? MediaPlaybackStatus::Playing
                                                   : MediaPlaybackStatus::Paused);
        auto now = GetTickCount64();
        if (now - p.lastTimeline >= 1000 || snapshot.playing != p.wasPlaying) {
            p.lastTimeline = now;
            p.wasPlaying = snapshot.playing;
            SystemMediaTransportControlsTimelineProperties timeline;
            auto span = [](double s) {
                return winrt::Windows::Foundation::TimeSpan((int64_t)(std::max(0., s) * 10000000));
            };
            timeline.StartTime(span(0));
            timeline.EndTime(span(display->duration));
            timeline.MinSeekTime(span(0));
            timeline.MaxSeekTime(span(display->duration));
            timeline.Position(span(snapshot.position));
            p.controls.UpdateTimelineProperties(timeline);
        }
    } catch (const winrt::hresult_error &) {
    }
}
void SystemIntegration::jobs(const std::vector<Job> &jobs) {
    auto &p = *impl_;
    bool active = false;
    double progress = -1;
    for (auto &j : jobs) {
        if (j.state == "running" || j.state == "publishing") {
            active = true;
            progress = j.progress;
        }
        auto found = p.states.find(j.id);
        if (found != p.states.end() && found->second != j.state &&
            (j.state == "complete" || j.state == "failed")) {
            auto notice = p.tray;
            notice.uFlags = NIF_INFO;
            notice.dwInfoFlags = j.state == "complete" ? NIIF_INFO : NIIF_WARNING;
            wcsncpy_s(notice.szInfoTitle,
                      j.state == "complete" ? L"処理が完了しました" : L"処理を完了できませんでした",
                      _TRUNCATE);
            wcsncpy_s(notice.szInfo, wide(j.title).c_str(), _TRUNCATE);
            Shell_NotifyIconW(NIM_MODIFY, &notice);
        }
        p.states[j.id] = j.state;
    }
    if (p.taskbar) {
        p.taskbar->SetProgressState(p.window, active ? (progress < 0 ? TBPF_INDETERMINATE : TBPF_NORMAL)
                                                     : TBPF_NOPROGRESS);
        if (active && progress >= 0)
            p.taskbar->SetProgressValue(p.window, (ULONGLONG)(progress * 1000), 1000);
    }
}
void SystemIntegration::trayEvent(LPARAM event) {
    auto &p = *impl_;
    UINT message = LOWORD(event);
    if (message == NIN_SELECT || message == NIN_KEYSELECT || message == WM_LBUTTONDBLCLK)
        PostMessageW(p.window, WM_SYSTEM_ACTION, (WPARAM)SystemAction::Show, 0);
    else if (message == WM_CONTEXTMENU || message == WM_RBUTTONUP) {
        auto menu = CreatePopupMenu();
        AppendMenuW(menu, MF_STRING, 1, L"ToneKeepを開く");
        AppendMenuW(menu, MF_STRING, 2, L"終了");
        POINT pos;
        GetCursorPos(&pos);
        SetForegroundWindow(p.window);
        auto result =
            TrackPopupMenu(menu, TPM_RETURNCMD | TPM_RIGHTBUTTON, pos.x, pos.y, 0, p.window, nullptr);
        DestroyMenu(menu);
        if (result)
            PostMessageW(p.window, WM_SYSTEM_ACTION,
                         (WPARAM)(result == 1 ? SystemAction::Show : SystemAction::Exit), 0);
    }
}
} // namespace tk
