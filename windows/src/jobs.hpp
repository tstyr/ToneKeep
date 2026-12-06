#pragma once
#include "media.hpp"
#include "store.hpp"
namespace tk {
class Jobs {
    Store &store_;
    std::function<void()> changed_;
    std::mutex mutex_;
    std::condition_variable_any wake_;
    std::map<int64_t, std::stop_source> activeStops_;
    std::atomic<uint64_t> revision_{0};
    std::jthread worker_, downloadOne_, downloadTwo_, watcher_;
    void loop(std::stop_token stop, int lane);
    void watch(std::stop_token stop);
    void execute(const Job &job, std::stop_token stop);
    void importFile(const fs::path &path, std::stop_token stop);

  public:
    Jobs(Store &store, std::function<void()> changed);
    ~Jobs();
    void wake();
    void cancel(int64_t id);
    void cancelAll();
};
} // namespace tk
