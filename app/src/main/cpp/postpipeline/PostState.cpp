//
// Created by eszdman on 22.11.2026.
//

#include "PostState.hpp"
#include "framework/kompute/GpuTimings.hpp"
#include <algorithm>
#include <cstring>

namespace photon::post {
const DenoiseSupport* PostState::validDenoiseSupport() const {
    if (!denoiseSupport || denoiseSupport->frames < 2 || denoiseSupport->width < 1 || denoiseSupport->height < 1)
        return nullptr;
    const auto samples = std::uint64_t(denoiseSupport->width) * denoiseSupport->height;
    return denoiseSupport->effective.size() == samples ? denoiseSupport : nullptr;
}

std::shared_ptr<kp::Memory> PostState::uploadHalf(const void* data, Size size, unsigned channels) const {
    const size_t elements = size_t(size.x) * size.y * channels;
    const auto host = kp::Memory::MemoryTypes::eHost;
    if (passes.storage == HalfStorage::image) {
        auto staging = std::static_pointer_cast<kp::TensorT<uint16_t>>(
            gpu::pooledHostHalfs(gpu, elements));
        std::memcpy(staging->data(), data, elements * sizeof(uint16_t));
        auto image = gpu.halfImage(size.x, size.y, channels);
        sequence->record<kp::OpCopy>(Resources{staging, image});
        return image;
    }
    auto buffer = gpu.tensorT<uint32_t>((elements + 1) / 2,
        gpu.getDeviceProperties().deviceType == vk::PhysicalDeviceType::eIntegratedGpu
            ? host : kp::Memory::MemoryTypes::eDevice);
    std::memcpy(buffer->data(), data, elements * sizeof(uint16_t));
    upload({buffer});
    return buffer;
}

Scalar PostState::uploadCalibrated(const std::vector<float>& values, Size size) const {
    if (passes.storage == HalfStorage::image) {
        // The standalone linear checkpoint accepts FP32 CFA values. A sampled descriptor accepts both formats.
        auto src = gpu.tensorT(values, kp::Memory::MemoryTypes::eHost);
        auto image = gpu.sampledR32f(size.x, size.y);
        sequence->record<kp::OpCopy>(Resources{src, image});
        return {image, size};
    }
    auto buffer = gpu.tensorT(values);
    upload({buffer});
    return {buffer, size};
}

void PostState::upload(const Resources& buffers) const {
    sequence->record<kp::OpSyncDevice>(buffers);
    constexpr auto readWrite =
        static_cast<vk::AccessFlagBits>(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    sequence->record<kp::OpMemoryBarrier>(buffers, vk::AccessFlagBits::eTransferWrite, readWrite,
                                         vk::PipelineStageFlagBits::eTransfer,
                                         vk::PipelineStageFlagBits::eComputeShader);
}

SampledR16f PostState::uploadLinearR16f(const std::vector<uint16_t>& texels, Size size) const {
    if (size.x <= 0 || size.y <= 0 || texels.size() != uint64_t(size.x) * size.y)
        throw std::invalid_argument("Invalid R16F texture dimensions");
    auto image = gpu.sampledR16f(size.x, size.y);
    auto staging = gpu.tensorT(texels, kp::Memory::MemoryTypes::eHost);
    sequence->record<kp::OpCopy>(Resources{staging, image});
    return {image, size};
}

PostState::~PostState() {
    try {
        awaitChunks();
    } catch (...) {
        // Device-lost teardown must not terminate during unwinding.
    }
}

void PostState::submitChunk() {
    if (gpuTimings) gpuTimings->endBatch();
    if (!sequence->isRecording()) sequence->begin();
    sequence->evalAsync();
    outstandingChunks.push_back(sequence);
    // Swap to a pooled sequence so recording continues while this chunk runs.
    // Reuse awaits the sequence's previous submission first.
    constexpr size_t poolSize = 4;
    std::shared_ptr<kp::Sequence> next;
    if (chunkPool.size() < poolSize) {
        next = gpu.sequence();
        chunkPool.push_back(next);
    } else {
        next = chunkPool[chunkCursor++ % chunkPool.size()];
        if (next->isRunning()) {
            next->evalAwait();
            outstandingChunks.erase(
                std::remove(outstandingChunks.begin(), outstandingChunks.end(), next),
                outstandingChunks.end());
        }
        next->clear();
    }
    sequence = next;
    passes.setSequence(*sequence);
    if (gpuTimings) gpuTimings->setSequence(*sequence);
}

void PostState::awaitChunks() {
    for (auto& chunk : outstandingChunks) {
        if (chunk->isRunning()) chunk->evalAwait();
    }
    outstandingChunks.clear();
}

Scalar PostState::scalar(Size size) const {
    if (passes.storage == HalfStorage::image)
        return {gpu::pooledHalfImage(gpu, size.x, size.y, 1), size};
    return {floatScratch(size).memory, size};
}

Plane<Format::r32f> PostState::floatScratch(Size size) const {
    return {gpu::pooledTensorFloats(gpu, size_t(size.x) * size.y), size};
}

Plane<Format::rg16f> PostState::rg(Size size) const {
    if (passes.storage == HalfStorage::image)
        return {gpu::pooledHalfImage(gpu, size.x, size.y, 2), size};
    return {gpu::pooledTensorWords(gpu, size_t(size.x) * size.y), size};
}

Rgba PostState::rgba(Size size) const {
    if (passes.storage == HalfStorage::image)
        return {gpu::pooledHalfImage(gpu, size.x, size.y, 4), size};
    return {gpu::pooledTensorWords(gpu, size_t(size.x) * size.y * 2), size};
}

void PostState::download(const Resources& buffers, bool resumeStage) {
    sequence->record<kp::OpMemoryBarrier>(
        buffers, vk::AccessFlagBits::eShaderWrite, vk::AccessFlagBits::eTransferRead,
        vk::PipelineStageFlagBits::eComputeShader, vk::PipelineStageFlagBits::eTransfer);
    sequence->record<kp::OpSyncLocal>(buffers);
    const char* stage = gpuTimings ? gpuTimings->stage() : nullptr;
    submitChunk();
    awaitChunks();
    sequence->clear();
    // The pass cache is segment-scoped: retaining it across downloads would
    // keep every intermediate plane of the shot alive until teardown.
    passes.clear();
    if (resumeStage && stage) gpuTimings->begin(stage);
}

} // namespace photon::post
