//
// Created by eszdman on 19.11.2026.
//

#include "ComputeContext.hpp"
#include "PipelineCache.hpp"
#include <kompute/Kompute.hpp>
#include <array>
#include <map>
#include <mutex>
#include <utility>
#include <vector>

namespace photon::gpu {
namespace {

// Bounded cross-shot pool of scratch planes, keyed by allocation kind and
// shape. Planes handed out are wrapped in an aliasing shared_ptr whose
// deleter returns the underlying allocation to the pool (under caps)
// instead of destroying it; the deleter captures the original shared_ptr,
// so there is no ownership cycle. The pool is registered per Manager in
// the ComputeContext constructor and released in its destructor body,
// while the device is still alive.
struct PlanePool {
    struct Entry {
        std::shared_ptr<kp::Memory> memory;
        size_t bytes;
    };
    std::mutex mutex;
    std::map<std::array<uint64_t, 3>, std::vector<Entry>> freePlanes;
    size_t retainedBytes = 0;
    size_t retainedHostBytes = 0;
};

constexpr size_t maxRetainedHostBytes = 128ull * 1024 * 1024;

constexpr size_t maxRetainedBytes = 256ull * 1024 * 1024;
constexpr size_t maxPerKey = 4;

std::mutex& registryMutex() {
    static std::mutex mutex;
    return mutex;
}
std::map<kp::Manager*, std::shared_ptr<PlanePool>>& registry() {
    static std::map<kp::Manager*, std::shared_ptr<PlanePool>> pools;
    return pools;
}
std::shared_ptr<PlanePool> poolFor(kp::Manager& gpu) {
    std::lock_guard lock(registryMutex());
    auto it = registry().find(&gpu);
    return it == registry().end() ? nullptr : it->second;
}

std::shared_ptr<kp::Memory> wrapPooled(std::shared_ptr<PlanePool> pool,
                                       std::array<uint64_t, 3> key, size_t bytes,
                                       std::shared_ptr<kp::Memory> memory) {
    if (!pool) return memory;
    const bool host = key[0] >= 4;
    return std::shared_ptr<kp::Memory>(memory.get(),
        [pool, key, bytes, memory, host](kp::Memory*) mutable {
            std::lock_guard lock(pool->mutex);
            auto& planes = pool->freePlanes[key];
            size_t& retained = host ? pool->retainedHostBytes : pool->retainedBytes;
            const size_t limit = host ? maxRetainedHostBytes : maxRetainedBytes;
            if (retained + bytes <= limit && planes.size() < maxPerKey) {
                planes.push_back({memory, bytes});
                retained += bytes;
            }
        });
}

std::shared_ptr<kp::Memory> checkout(const std::shared_ptr<PlanePool>& pool,
                                     const std::array<uint64_t, 3>& key) {
    if (!pool) return nullptr;
    std::lock_guard lock(pool->mutex);
    auto it = pool->freePlanes.find(key);
    if (it == pool->freePlanes.end() || it->second.empty()) return nullptr;
    auto entry = it->second.back();
    it->second.pop_back();
    if (key[0] >= 4) pool->retainedHostBytes -= entry.bytes;
    else pool->retainedBytes -= entry.bytes;
    return entry.memory;
}

} // namespace

ComputeContext::ComputeContext(const std::filesystem::path &directory, QueuePriority priority)
    : manager_(std::make_unique<kp::Manager>(0, std::vector<uint32_t>{}, std::vector<std::string>{},
                                             priority == QueuePriority::background)) {
    initializePipelineCache(*manager_, directory);
    std::lock_guard lock(registryMutex());
    registry()[manager_.get()] = std::make_shared<PlanePool>();
}

ComputeContext::~ComputeContext() {
    // Release pooled planes while the device is still alive (member
    // destruction runs after this body).
    std::lock_guard lock(registryMutex());
    registry().erase(manager_.get());
}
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

std::shared_ptr<kp::Memory> pooledHalfImage(kp::Manager& gpu, int width, int height, int channels) {
    auto pool = poolFor(gpu);
    const std::array<uint64_t, 3> key{1, uint64_t(width), uint64_t(height) * uint64_t(channels)};
    const size_t bytes = size_t(width) * size_t(height) * size_t(channels) * 2;
    if (auto memory = checkout(pool, key)) return wrapPooled(pool, key, bytes, memory);
    return wrapPooled(pool, key, bytes, gpu.halfImage(width, height, channels));
}

std::shared_ptr<kp::Memory> pooledTensorWords(kp::Manager& gpu, size_t elements) {
    auto pool = poolFor(gpu);
    const std::array<uint64_t, 3> key{2, uint64_t(elements), 0};
    const size_t bytes = elements * sizeof(uint32_t);
    if (auto memory = checkout(pool, key)) return wrapPooled(pool, key, bytes, memory);
    return wrapPooled(pool, key, bytes,
                      gpu.tensorT<uint32_t>(elements, kp::Memory::MemoryTypes::eStorage));
}

std::shared_ptr<kp::Memory> pooledHostWords(kp::Manager& gpu, size_t elements) {
    auto pool = poolFor(gpu);
    const std::array<uint64_t, 3> key{4, uint64_t(elements), 0};
    const size_t bytes = elements * sizeof(uint32_t);
    if (auto memory = checkout(pool, key)) return wrapPooled(pool, key, bytes, memory);
    return wrapPooled(pool, key, bytes,
                      gpu.tensorT<uint32_t>(elements, kp::Memory::MemoryTypes::eHost));
}

std::shared_ptr<kp::Memory> pooledHostHalfs(kp::Manager& gpu, size_t elements) {
    auto pool = poolFor(gpu);
    const std::array<uint64_t, 3> key{5, uint64_t(elements), 0};
    const size_t bytes = elements * sizeof(uint16_t);
    if (auto memory = checkout(pool, key)) return wrapPooled(pool, key, bytes, memory);
    return wrapPooled(pool, key, bytes,
                      gpu.tensorT<uint16_t>(elements, kp::Memory::MemoryTypes::eHost));
}

std::shared_ptr<kp::Memory> pooledHostFloats(kp::Manager& gpu, size_t elements) {
    auto pool = poolFor(gpu);
    const std::array<uint64_t, 3> key{6, uint64_t(elements), 0};
    const size_t bytes = elements * sizeof(float);
    if (auto memory = checkout(pool, key)) return wrapPooled(pool, key, bytes, memory);
    return wrapPooled(pool, key, bytes,
                      gpu.tensorT<float>(elements, kp::Memory::MemoryTypes::eHost));
}

std::shared_ptr<kp::Memory> pooledDeviceWords(kp::Manager& gpu, size_t elements) {
    auto pool = poolFor(gpu);
    const std::array<uint64_t, 3> key{7, uint64_t(elements), 0};
    const size_t bytes = elements * sizeof(uint32_t);
    if (auto memory = checkout(pool, key)) return wrapPooled(pool, key, bytes, memory);
    return wrapPooled(pool, key, bytes,
                      gpu.tensorT<uint32_t>(elements, kp::Memory::MemoryTypes::eDevice));
}

std::shared_ptr<kp::Memory> pooledTensorFloats(kp::Manager& gpu, size_t elements) {
    auto pool = poolFor(gpu);
    const std::array<uint64_t, 3> key{3, uint64_t(elements), 0};
    const size_t bytes = elements * sizeof(float);
    if (auto memory = checkout(pool, key)) return wrapPooled(pool, key, bytes, memory);
    return wrapPooled(pool, key, bytes,
                      gpu.tensorT<float>(elements, kp::Memory::MemoryTypes::eStorage));
}
} // namespace photon::gpu
