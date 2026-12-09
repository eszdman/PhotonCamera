//
// Created by eszdman on 21.11.2026.
//

#include "PostPass.hpp"
#include <cmrc/cmrc.hpp>
#include <cstring>
CMRC_DECLARE(post);

namespace photon::post {
HalfStorage postStorage(const kp::Manager& gpu, std::initializer_list<Size> extents) {
#if !defined(PHOTON_POST_FORCE_BUFFERS)
    if (gpu.supportsHalfImages()) {
        const auto limit = gpu.getDeviceProperties().limits.maxImageDimension2D;
        const auto fits = [limit](Size extent) { return extent.x <= int64_t(limit) && extent.y <= int64_t(limit); };
        if (std::all_of(extents.begin(), extents.end(), fits)) return HalfStorage::image;
    }
#endif
    return gpu.supportsHalfTexelBuffers() ? HalfStorage::texelBuffer : HalfStorage::packedBuffer;
}

HalfTexels postDescriptors(HalfStorage storage, const HalfTexels& texels) {
    HalfTexels result;
    if (storage == HalfStorage::packedBuffer) return result;
    for (auto binding : texels) {
        using Type = vk::DescriptorType;
        if (storage == HalfStorage::image) {
            if (binding.type == Type::eUniformTexelBuffer) binding.type = Type::eCombinedImageSampler;
            if (binding.type == Type::eStorageTexelBuffer) binding.type = Type::eStorageImage;
        } else if (binding.type == Type::eStorageImage || binding.type == Type::eCombinedImageSampler) {
            continue;
        }
        result.push_back(binding);
    }
    return result;
}

std::vector<uint32_t> shaderWords(HalfStorage storage, const char* shader) {
    const auto suffix = storage == HalfStorage::image ? ".spv.image" : storage == HalfStorage::texelBuffer ? ".spv.fp16" : ".spv";
    const auto file = cmrc::post::get_filesystem().open(std::string(shader) + suffix);
    std::vector<uint32_t> words(file.size() / sizeof(uint32_t));
    std::memcpy(words.data(), file.begin(), file.size());
    return words;
}


namespace {
constexpr size_t maxCacheRetainedBytes = 768ull * 1024 * 1024;
std::mutex& cacheRegistryMutex() {
    static std::mutex mutex;
    return mutex;
}
std::map<kp::Manager*, std::pair<vk::Device, std::shared_ptr<PassCacheState>>>& cacheRegistry() {
    static std::map<kp::Manager*, std::pair<vk::Device, std::shared_ptr<PassCacheState>>> registry;
    return registry;
}
} // namespace

std::shared_ptr<PassCacheState> passCacheFor(kp::Manager& gpu) {
    const vk::Device device = gpu.timestampDevice();
    std::lock_guard lock(cacheRegistryMutex());
    auto& registry = cacheRegistry();
    auto it = registry.find(&gpu);
    if (it != registry.end() && it->second.first == device) return it->second.second;
    auto state = std::make_shared<PassCacheState>();
    registry[&gpu] = {device, state};
    return state;
}

PassCacheKey passCacheKey(const char* shader, const std::array<uint32_t, 3>& groups,
                          const Resources& buffers, bool tileVariant, HalfStorage storage) {
    PassCacheKey key;
    key.shader = shader;
    key.groups = groups;
    key.tileVariant = tileVariant;
    key.storage = storage;
    key.buffers.reserve(buffers.size());
    for (const auto& buffer : buffers) key.buffers.push_back(buffer.get());
    return key;
}

std::shared_ptr<CachedPass> passCacheFind(const std::shared_ptr<PassCacheState>& cache,
                                          const PassCacheKey& key) {
    std::lock_guard lock(cache->mutex);
    auto it = cache->entries.find(key);
    return it == cache->entries.end() ? nullptr : it->second;
}

std::shared_ptr<CachedPass> passCacheInsert(const std::shared_ptr<PassCacheState>& cache,
                                            PassCacheKey key, std::shared_ptr<CachedPass> pass) {
    std::lock_guard lock(cache->mutex);
    auto it = cache->entries.find(key);
    if (it != cache->entries.end()) return it->second;
    size_t freshBytes = 0;
    for (const auto& buffer : pass->buffers) {
        if (!cache->retainedBytesByBuffer.count(buffer.get()))
            freshBytes += size_t(buffer->memorySize());
    }
    if (cache->retainedBytes + freshBytes > maxCacheRetainedBytes) {
        cache->entries.clear();
        cache->retainedBytesByBuffer.clear();
        cache->retainedBytes = 0;
        freshBytes = 0;
        for (const auto& buffer : pass->buffers) {
            if (!cache->retainedBytesByBuffer.count(buffer.get()))
                freshBytes += size_t(buffer->memorySize());
        }
    }
    for (const auto& buffer : pass->buffers) {
        if (cache->retainedBytesByBuffer.emplace(buffer.get(), size_t(buffer->memorySize())).second)
            cache->retainedBytes += size_t(buffer->memorySize());
    }
    cache->entries.emplace(std::move(key), pass);
    return pass;
}

void TilePasses::prepare(const char* shader, const kp::Workgroup& groups, Resources buffers, const HalfTexels& texels) {
    const std::array<uint32_t, 3> groupArray{groups[0], groups[1], groups[2]};
    auto key = passCacheKey(shader, groupArray, buffers, true, storage_);
    if (auto cached = passCacheFind(cache_, key)) {
        passes_.push_back(cached);
        return;
    }
    auto algorithm = postAlgorithm(gpu_, buffers, shaderWords(storage_, shader), groups, std::vector{Tile{}}, texels, storage_);
    passes_.push_back(passCacheInsert(cache_, std::move(key),
                                       std::make_shared<CachedPass>(CachedPass{buffers, algorithm})));
}

void computeBarrier(kp::Sequence& sequence, const Resources& resources) {
    constexpr auto compute = vk::PipelineStageFlagBits::eComputeShader;
    constexpr auto readWrite =
        static_cast<vk::AccessFlagBits>(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    sequence.record<kp::OpMemoryBarrier>(resources, readWrite, readWrite, compute, compute);
}

void TilePasses::record(kp::Sequence& sequence, const Tile& tile) const {
    for (const auto& pass : passes_) {
        // Also orders the previous tile's readers before scratch is overwritten.
        computeBarrier(sequence, pass->buffers);
        sequence.record<kp::OpAlgoDispatch>(pass->algorithm, std::vector<Tile>{tile});
    }
}
} // namespace photon::post
