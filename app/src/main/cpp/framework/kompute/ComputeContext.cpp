//
// Created by eszdman on 19.11.2026.
//

#include "ComputeContext.hpp"
#include "PipelineCache.hpp"
#include <kompute/Kompute.hpp>
#include <map>
#include <mutex>

namespace photon::gpu {
ComputeContext::ComputeContext(const std::filesystem::path &directory, QueuePriority priority)
    : manager_(std::make_unique<kp::Manager>(0, std::vector<uint32_t>{}, std::vector<std::string>{},
                                             priority == QueuePriority::background)) {
    initializePipelineCache(*manager_, directory);
}

ComputeContext::~ComputeContext() = default;
kp::Manager& ComputeContext::device() const { return *manager_; }

std::shared_ptr<ComputeContext> ComputeContext::shared(const std::filesystem::path& directory,
                                                       QueuePriority priority) {
    static std::mutex mutex;
    static std::map<std::pair<std::string, int>, std::shared_ptr<ComputeContext>> contexts;
    const auto key = std::make_pair(directory.string(), int(priority));
    std::lock_guard lock(mutex);
    auto it = contexts.find(key);
    if (it != contexts.end()) {
        // Prune refcounts that expired since the last shot so the weak
        // managed lists stay bounded across the process lifetime.
        it->second->device().clear();
        return it->second;
    }
    auto context = std::make_shared<ComputeContext>(directory, priority);
    contexts.emplace(key, context);
    return context;
}
} // namespace photon::gpu
