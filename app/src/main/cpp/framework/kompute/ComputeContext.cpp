//
// Created by eszdman on 19.11.2026.
//

#include "ComputeContext.hpp"
#include "PipelineCache.hpp"
#include <kompute/Kompute.hpp>

namespace photon::gpu {
ComputeContext::ComputeContext(const std::filesystem::path &directory, QueuePriority priority)
    : manager_(std::make_unique<kp::Manager>(0, std::vector<uint32_t>{}, std::vector<std::string>{},
                                             priority == QueuePriority::background)) {
    initializePipelineCache(*manager_, directory);
}

ComputeContext::~ComputeContext() = default;
kp::Manager& ComputeContext::device() const { return *manager_; }
} // namespace photon::gpu
