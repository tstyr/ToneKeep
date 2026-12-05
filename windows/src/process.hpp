#pragma once
#include "common.hpp"
namespace tk {
std::wstring quoteArgument(std::wstring_view argument);
class Process {
    Handle job_, process_, pipe_;

  public:
    Process(const fs::path &executable, const std::vector<std::wstring> &arguments, const fs::path &cwd = {},
            bool mergeError = true);
    ~Process();
    Process(const Process &) = delete;
    Process &operator=(const Process &) = delete;
    size_t read(std::span<std::byte> buffer);
    bool running() const;
    DWORD exitCode() const;
    void cancel();
};
struct ProcessResult {
    DWORD code;
    std::string output;
};
ProcessResult runProcess(const fs::path &executable, const std::vector<std::wstring> &args,
                         std::stop_token stop = {}, std::chrono::seconds timeout = std::chrono::seconds(120),
                         std::function<void(std::string_view)> line = {}, const fs::path &cwd = {});
void requireActive(std::stop_token stop);
} // namespace tk
