#include "ui.hpp"
#include <shellapi.h>
#include <shobjidl.h>
int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, LPWSTR, int show) {
    tk::appStartTick = GetTickCount64();
    SetCurrentProcessExplicitAppUserModelID(L"ToneKeep.Windows");
    SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    HRESULT result = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    int code = 1;
    try {
        int count = 0;
        auto argv = CommandLineToArgvW(GetCommandLineW(), &count);
        std::vector<std::wstring> args;
        for (int i = 1; i < count; ++i)
            args.emplace_back(argv[i]);
        LocalFree(argv);
        tk::App app(instance);
        code = app.run(show, args);
    } catch (const std::exception &e) {
        MessageBoxW(nullptr, tk::wide(e.what()).c_str(), L"ToneKeep", MB_OK | MB_ICONERROR);
    }
    if (SUCCEEDED(result))
        CoUninitialize();
    return code;
}
