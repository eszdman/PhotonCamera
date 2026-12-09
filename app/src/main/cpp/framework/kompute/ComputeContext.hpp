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

    // Process-lifetime shared context for a (cache directory, priority) pair.
    // Kompute tracks tensors/algorithms/sequences by weak_ptr, so planes
    // still free by refcount at shot end; only the device, queue pools and
    // pipeline cache persist, avoiding per-shot create/teardown cost.
    static std::shared_ptr<ComputeContext> shared(const std::filesystem::path& pipelineCacheDirectory = {},
                                                  QueuePriority priority = QueuePriority::normal);

  private:
    std::unique_ptr<kp::Manager> manager_;
};
} // namespace photon::gpu
