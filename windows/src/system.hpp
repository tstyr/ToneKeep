#pragma once
#include "audio.hpp"
namespace tk {
constexpr UINT WM_SYSTEM_ACTION = WM_APP + 10, WM_TRAY_EVENT = WM_APP + 11;
enum class SystemAction {
    Play,
    Pause,
    Next,
    Previous,
    Stop,
    Seek,
    Show,
    Exit
};
class SystemIntegration {
    struct Impl;
    std::unique_ptr<Impl> impl_;

  public:
    explicit SystemIntegration(HWND window);
    ~SystemIntegration();
    void playback(const AudioSnapshot &snapshot, const Track *display);
    void jobs(const std::vector<Job> &jobs);
    void trayEvent(LPARAM event);
};
} // namespace tk
