#include "common.hpp"
#include <iostream>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Media.Control.h>
#include <winrt/Windows.Media.h>
int main(int argc, char **argv) {
    try {
        tk::ComApartment apartment;
        using namespace winrt::Windows::Media::Control;
        auto manager = GlobalSystemMediaTransportControlsSessionManager::RequestAsync().get();
        tk::Json result = tk::Json::array();
        for (auto session : manager.GetSessions()) {
            std::wstring source = session.SourceAppUserModelId().c_str();
            std::transform(source.begin(), source.end(), source.begin(),
                           [](wchar_t c) { return (wchar_t)towlower(c); });
            if (source.find(L"tonekeep") == std::wstring::npos)
                continue;
            auto metadata = session.TryGetMediaPropertiesAsync().get();
            auto timeline = session.GetTimelineProperties();
            auto playback = session.GetPlaybackInfo();
            if (argc > 1 && std::string_view(argv[1]) == "--pause") {
                if (!session.TryPauseAsync().get())
                    throw std::runtime_error("OS pause was rejected");
            }
            result.push_back({{"title", tk::utf8(metadata.Title().c_str())},
                              {"artist", tk::utf8(metadata.Artist().c_str())},
                              {"album", tk::utf8(metadata.AlbumTitle().c_str())},
                              {"status", (int)playback.PlaybackStatus()},
                              {"position", timeline.Position().count() / 10000000.},
                              {"duration", timeline.EndTime().count() / 10000000.}});
        }
        std::cout << result.dump(2) << '\n';
        return result.empty() ? 2 : 0;
    } catch (const std::exception &e) {
        std::cerr << e.what() << '\n';
        return 1;
    } catch (const winrt::hresult_error &e) {
        std::wcerr << e.message().c_str() << '\n';
        return 1;
    }
}
