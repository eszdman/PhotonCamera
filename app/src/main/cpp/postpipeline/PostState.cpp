//
// Created by eszdman on 22.11.2026.
//

#include "PostState.hpp"
#include "framework/kompute/GpuTimings.hpp"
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
        auto staging = gpu.tensorT<uint16_t>(elements, host);
        std::memcpy(staging->data(), data, elements * sizeof(uint16_t));
        auto image = gpu.halfImage(size.x, size.y, channels);
        sequence.record<kp::OpCopy>(Resources{staging, image});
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
        sequence.record<kp::OpCopy>(Resources{src, image});
        return {image, size};
    }
    auto buffer = gpu.tensorT(values);
    upload({buffer});
    return {buffer, size};
}

void PostState::upload(const Resources& buffers) const {
    sequence.record<kp::OpSyncDevice>(buffers);
    constexpr auto readWrite =
        static_cast<vk::AccessFlagBits>(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    sequence.record<kp::OpMemoryBarrier>(buffers, vk::AccessFlagBits::eTransferWrite, readWrite,
                                         vk::PipelineStageFlagBits::eTransfer,
                                         vk::PipelineStageFlagBits::eComputeShader);
}

SampledR16f PostState::uploadLinearR16f(const std::vector<uint16_t>& texels, Size size) const {
    if (size.x <= 0 || size.y <= 0 || texels.size() != uint64_t(size.x) * size.y)
        throw std::invalid_argument("Invalid R16F texture dimensions");
    auto image = gpu.sampledR16f(size.x, size.y);
    auto staging = gpu.tensorT(texels, kp::Memory::MemoryTypes::eHost);
    sequence.record<kp::OpCopy>(Resources{staging, image});
    return {image, size};
}

void PostState::download(const Resources& buffers, bool resumeStage) {
    sequence.record<kp::OpMemoryBarrier>(
        buffers, vk::AccessFlagBits::eShaderWrite, vk::AccessFlagBits::eTransferRead,
        vk::PipelineStageFlagBits::eComputeShader, vk::PipelineStageFlagBits::eTransfer);
    sequence.record<kp::OpSyncLocal>(buffers);
    const char* stage = gpuTimings ? gpuTimings->stage() : nullptr;
    if (gpuTimings) gpuTimings->endBatch();
    sequence.eval();
    sequence.clear();
    passes.clear();
    if (resumeStage && stage) gpuTimings->begin(stage);
}

} // namespace photon::post
