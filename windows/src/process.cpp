#include "process.hpp"
namespace tk {
std::wstring quoteArgument(std::wstring_view arg) {
    std::wstring result = L"\"";
    size_t slashes = 0;
    for (auto c : arg) {
        if (c == L'\\') {
            ++slashes;
            continue;
        }
        if (c == L'\"')
            result.append(slashes * 2 + 1, L'\\');
        else
            result.append(slashes, L'\\');
        slashes = 0;
        result += c;
    }
    result.append(slashes * 2, L'\\');
    result += L'\"';
    return result;
}
Process::Process(const fs::path &executable, const std::vector<std::wstring> &args, const fs::path &cwd,
                 bool mergeError) {
    if (!executable.is_absolute() || !fs::is_regular_file(executable))
        throw std::runtime_error("Executable must be an existing absolute file");
    std::wstring command = quoteArgument(executable.wstring());
    for (auto &a : args)
        command += L" " + quoteArgument(a);
    if (command.size() >= 32767)
        throw std::runtime_error("コマンドが長すぎます。");
    SECURITY_ATTRIBUTES sa{sizeof(sa), nullptr, TRUE};
    HANDLE readHandle{}, writeHandle{};
    if (!CreatePipe(&readHandle, &writeHandle, &sa, 65536))
        throw std::runtime_error(utf8(winError()));
    pipe_.reset(readHandle);
    Handle write(writeHandle);
    SetHandleInformation(pipe_, HANDLE_FLAG_INHERIT, 0);
    Handle input(CreateFileW(L"NUL", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa, OPEN_EXISTING, 0,
                             nullptr));
    Handle error;
    if (!mergeError)
        error.reset(CreateFileW(L"NUL", GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &sa, OPEN_EXISTING,
                                0, nullptr));
    if (!input || (!mergeError && !error))
        throw std::runtime_error(utf8(winError()));
    SIZE_T attrSize{};
    InitializeProcThreadAttributeList(nullptr, 1, 0, &attrSize);
    std::vector<std::byte> attrs(attrSize);
    auto attr = (PPROC_THREAD_ATTRIBUTE_LIST)attrs.data();
    if (!InitializeProcThreadAttributeList(attr, 1, 0, &attrSize))
        throw std::runtime_error(utf8(winError()));
    HANDLE inherited[] = {write.value, input.value, mergeError ? write.value : error.value};
    SIZE_T count = mergeError ? 2 : 3;
    if (!UpdateProcThreadAttribute(attr, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, inherited,
                                   sizeof(HANDLE) * count, nullptr, nullptr)) {
        DeleteProcThreadAttributeList(attr);
        throw std::runtime_error(utf8(winError()));
    }
    STARTUPINFOEXW si{};
    si.StartupInfo.cb = sizeof(si);
    si.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    si.StartupInfo.hStdInput = input;
    si.StartupInfo.hStdOutput = write;
    si.StartupInfo.hStdError = mergeError ? write : error;
    si.lpAttributeList = attr;
    job_.reset(CreateJobObjectW(nullptr, nullptr));
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    if (!job_ || !SetInformationJobObject(job_, JobObjectExtendedLimitInformation, &limits, sizeof(limits))) {
        DeleteProcThreadAttributeList(attr);
        throw std::runtime_error(utf8(winError()));
    }
    PROCESS_INFORMATION pi{};
    BOOL ok = CreateProcessW(executable.c_str(), command.data(), nullptr, nullptr, TRUE,
                             CREATE_SUSPENDED | CREATE_NO_WINDOW | EXTENDED_STARTUPINFO_PRESENT |
                                 CREATE_UNICODE_ENVIRONMENT,
                             nullptr, cwd.empty() ? nullptr : cwd.c_str(), &si.StartupInfo, &pi);
    DWORD failure = GetLastError();
    DeleteProcThreadAttributeList(attr);
    if (!ok)
        throw std::runtime_error(utf8(winError(failure)));
    process_.reset(pi.hProcess);
    Handle thread(pi.hThread);
    if (!AssignProcessToJobObject(job_, process_)) {
        TerminateProcess(process_, 1);
        throw std::runtime_error("子プロセスを安全に管理できません: " + utf8(winError()));
    }
    if (ResumeThread(thread) == (DWORD)-1) {
        cancel();
        throw std::runtime_error(utf8(winError()));
    }
}
Process::~Process() {
    cancel();
}
bool Process::running() const {
    return process_ && WaitForSingleObject(process_, 0) == WAIT_TIMEOUT;
}
DWORD Process::exitCode() const {
    DWORD code = 1;
    if (process_)
        GetExitCodeProcess(process_, &code);
    return code;
}
void Process::cancel() {
    if (job_)
        TerminateJobObject(job_, ERROR_CANCELLED);
    if (process_)
        WaitForSingleObject(process_, 3000);
}
size_t Process::read(std::span<std::byte> buffer) {
    DWORD available{};
    if (!PeekNamedPipe(pipe_, nullptr, 0, nullptr, &available, nullptr))
        return 0;
    if (!available)
        return 0;
    DWORD received{};
    if (!ReadFile(pipe_, buffer.data(), (DWORD)std::min<size_t>(available, buffer.size()), &received,
                  nullptr))
        return 0;
    return received;
}
void requireActive(std::stop_token stop) {
    if (stop.stop_requested())
        throw std::runtime_error("中止しました。");
}
ProcessResult runProcess(const fs::path &exe, const std::vector<std::wstring> &args, std::stop_token stop,
                         std::chrono::seconds timeout, std::function<void(std::string_view)> line,
                         const fs::path &cwd) {
    requireActive(stop);
    Process child(exe, args, cwd);
    auto end = std::chrono::steady_clock::now() + timeout;
    std::string result, pending;
    std::byte buffer[32768];
    while (true) {
        requireActive(stop);
        if (std::chrono::steady_clock::now() >= end)
            throw std::runtime_error("処理がタイムアウトしました。");
        auto count = child.read(buffer);
        if (count) {
            std::string_view chunk((char *)buffer, count);
            if (result.size() + count <= 16 * 1024 * 1024)
                result.append(chunk);
            else if (!line)
                throw std::runtime_error("処理結果が大きすぎます。");
            if (line) {
                pending.append(chunk);
                size_t index;
                while ((index = pending.find_first_of("\r\n")) != std::string::npos) {
                    if (index)
                        line(std::string_view(pending.data(), index));
                    pending.erase(0, index + 1);
                }
                if (pending.size() > 65536)
                    pending.clear();
            }
        } else if (!child.running())
            break;
        else
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    if (line && !pending.empty())
        line(pending);
    requireActive(stop);
    return {child.exitCode(), std::move(result)};
}
} // namespace tk
