//
// Created by eszdman on 19.11.2026.
//

#pragma once
#include <filesystem>
#include <memory>

namespace kp { class Manager; }

namespace photon::gpu {
class ComputeContext {
  public:
    enum class QueuePriority { normal, background };
    explicit ComputeContext(const std::filesystem::path& pipelineCacheDirectory = {},
                            QueuePriority priority = QueuePriority::normal);
    ~ComputeContext();
    kp::Manager& device() const;

  private:
    std::unique_ptr<kp::Manager> manager_;
};
} // namespace photon::gpu
