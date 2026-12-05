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

void TilePasses::prepare(const char* shader, const kp::Workgroup& groups, Resources buffers, const HalfTexels& texels) {
    auto algorithm = postAlgorithm(gpu_, buffers, shaderWords(storage_, shader), groups, std::vector{Tile{}}, texels, storage_);
    passes_.push_back({std::move(buffers), std::move(algorithm)});
}

void computeBarrier(kp::Sequence& sequence, const Resources& resources) {
    constexpr auto compute = vk::PipelineStageFlagBits::eComputeShader;
    constexpr auto readWrite =
        static_cast<vk::AccessFlagBits>(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    sequence.record<kp::OpMemoryBarrier>(resources, readWrite, readWrite, compute, compute);
}

void TilePasses::record(kp::Sequence& sequence, const Tile& tile) const {
    for (const Pass& pass : passes_) {
        // Also orders the previous tile's readers before scratch is overwritten.
        computeBarrier(sequence, pass.buffers);
        sequence.record<kp::OpAlgoDispatch>(pass.algorithm, std::vector<Tile>{tile});
    }
}
} // namespace photon::post
