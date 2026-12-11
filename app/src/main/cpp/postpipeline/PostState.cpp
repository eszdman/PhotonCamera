//
// Created by eszdman on 22.11.2026.
//

#include "PostState.hpp"
#include "framework/kompute/GpuTimings.hpp"
#include <cstring>

namespace photon::post {
namespace {
using DataType = kp::Memory::DataTypes;
using MemoryType = kp::Memory::MemoryTypes;

// Leave a copied texture ready for the graph's next sampled/storage binding.
class CopyTextureToHost final : public kp::OpBase {
  public:
    CopyTextureToHost(std::shared_ptr<kp::Image> image, std::shared_ptr<kp::Tensor> host)
        : image_(std::move(image)), host_(std::move(host)) {}
    void record(const vk::CommandBuffer& cmd) override {
        using Access = vk::AccessFlagBits;
        using Stage = vk::PipelineStageFlagBits;
        image_->recordPrimaryImageBarrier(cmd, Access::eMemoryWrite, Access::eTransferRead,
            Stage::eAllCommands, Stage::eTransfer, vk::ImageLayout::eTransferSrcOptimal);
        const vk::BufferImageCopy region(0, 0, 0, {vk::ImageAspectFlagBits::eColor, 0, 0, 1},
                                        {0, 0, 0}, {image_->getX(), image_->getY(), 1});
        cmd.copyImageToBuffer(*image_->getPrimaryImage(), vk::ImageLayout::eTransferSrcOptimal,
                              *host_->getPrimaryBuffer(), region);
        image_->recordPrimaryImageBarrier(cmd, Access::eTransferRead,
            static_cast<Access>(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT),
            Stage::eTransfer, Stage::eComputeShader, vk::ImageLayout::eGeneral);
        host_->recordPrimaryMemoryBarrier(cmd, Access::eTransferWrite, Access::eHostRead,
                                         Stage::eTransfer, Stage::eHost);
    }
    void preEval(const vk::CommandBuffer&) override {}
    void postEval(const vk::CommandBuffer&) override {}
  private:
    std::shared_ptr<kp::Image> image_;
    std::shared_ptr<kp::Tensor> host_;
};
}

std::shared_ptr<kp::Image> PostState::postImage(Size size, unsigned channels, DataType type, bool hostReadable) const {
    if (!fitsPostImage(gpu.getDeviceProperties().limits, size))
        throw std::length_error("Post image exceeds Vulkan image dimensions");
    if (hostReadable) {
        try {
            return gpu.postImage(size.x, size.y, channels, type, true);
        } catch (const vk::FormatNotSupportedError&) {
            // Linear tiling is optional for this combination of format and image usages.
        } catch (const vk::MemoryMapFailedError&) {
            // Unable to map the producer; keep an optimal texture and use staged reads.
        } catch (const kp::Image::UnsupportedHostImage&) {
            // The extent/filtering, host layout or host-visible memory type is unavailable.
        }
    }
    return gpu.postImage(size.x, size.y, channels, type);
}

Sdr PostState::sdr(Size size, bool hostReadable) const {
    // Keep packed RGBA8 exact in an R32_UINT image until CPU readback.
    return {postImage(size, 1, DataType::eUnsignedInt, hostReadable), size};
}

Sdr PostState::uploadSdr(const SdrImage& data, bool hostReadable) const {
    const auto size = data.size;
    if (size.x <= 0 || size.y <= 0 || data.pixels.size() != uint64_t(size.x) * size.y)
        throw std::invalid_argument("Invalid RGBA8 pixel data");
    auto plane = sdr(size, hostReadable);
    uploadImage(data.pixels, plane.memory);
    return plane;
}

Plane<Format::r32ui> PostState::uintImage(Size size) const {
    return {postImage(size, 1, DataType::eUnsignedInt), size};
}

Plane<Format::r32f> PostState::fullFloat(Size size) const {
    return {postImage(size, 1, DataType::eFloat), size};
}

Plane<Format::r32f> PostState::uploadR32f(const std::vector<float>& values, Size size) const {
    if (size.x <= 0 || size.y <= 0 || values.size() != uint64_t(size.x) * size.y)
        throw std::invalid_argument("Invalid R32F pixel data");
    auto plane = fullFloat(size);
    uploadImage(values, plane.memory);
    return plane;
}

Plane<Format::rgba32f> PostState::uploadRgba32f(const std::vector<float>& values, Size size) const {
    if (size.x <= 0 || size.y <= 0 || values.size() % 4 || values.size() / 4 != uint64_t(size.x) * size.y)
        throw std::invalid_argument("Invalid RGBA32F pixel data");
    auto image = postImage(size, 4, DataType::eFloat);
    uploadImage(values, image);
    return {image, size};
}

const DenoiseSupport* PostState::validDenoiseSupport() const {
    if (!denoiseSupport || denoiseSupport->frames < 2 || denoiseSupport->width < 1 || denoiseSupport->height < 1)
        return nullptr;
    const auto samples = std::uint64_t(denoiseSupport->width) * denoiseSupport->height;
    return denoiseSupport->effective.size() == samples ? denoiseSupport : nullptr;
}

std::shared_ptr<kp::Image> PostState::uploadHalf(const void* data, Size size, unsigned channels, bool hostReadable) const {
    auto image = postImage(size, channels, DataType::eUnsignedShort, hostReadable);
    const size_t elements = size_t(size.x) * size.y * channels;
    auto staging = gpu.tensorT<uint16_t>(elements, MemoryType::eHost);
    std::memcpy(staging->data(), data, elements * sizeof(uint16_t));
    sequence.record<kp::OpCopy>(Resources{staging, image});
    return image;
}

Scalar PostState::uploadCalibrated(const std::vector<float>& values, Size size) const {
    // A floating-point sampler can also read the full-precision CFA checkpoint input.
    return {uploadR32f(values, size).memory, size};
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
    return {uploadHalf(texels.data(), size, 1), size};
}

template <class T>
std::shared_ptr<kp::TensorT<T>> PostState::readbackImage(const std::shared_ptr<kp::Image>& image,
                                                       size_t elements, bool resumeStage) {
    auto host = gpu.tensorT<T>(elements, MemoryType::eHost);
    sequence.record<kp::OpMemoryBarrier>(Resources{image}, vk::AccessFlagBits::eShaderWrite,
        vk::AccessFlagBits::eTransferRead, vk::PipelineStageFlagBits::eComputeShader,
        vk::PipelineStageFlagBits::eTransfer);
    sequence.record<kp::OpCopy>(Resources{image, host});
    sequence.record<kp::OpMemoryBarrier>(Resources{host}, vk::AccessFlagBits::eTransferWrite,
        vk::AccessFlagBits::eHostRead, vk::PipelineStageFlagBits::eTransfer, vk::PipelineStageFlagBits::eHost);
    submitReadback(resumeStage);
    return host;
}

std::shared_ptr<kp::TensorT<uint32_t>> PostState::readbackSdr(const Sdr& plane, bool resumeStage) {
    return readbackImage<uint32_t>(plane.memory, size_t(plane.size.x) * plane.size.y, resumeStage);
}

std::vector<uint32_t> PostState::readbackRgba(const Rgba& plane) {
    const size_t pixels = size_t(plane.size.x) * plane.size.y;
    auto host = readbackImage<uint16_t>(plane.memory, pixels * 4, false);
    std::vector<uint32_t> packed(pixels * 2);
    std::memcpy(packed.data(), host->data(), packed.size() * sizeof(uint32_t));
    return packed;
}

std::vector<PostState::HostPlane> PostState::readTextureViews(std::initializer_list<std::shared_ptr<kp::Image>> images) {
    std::vector<HostPlane> views;
    views.reserve(images.size());
    for (const auto& image : images) {
        if (image->hostReadable()) {
            sequence.record<kp::OpMemoryBarrier>(Resources{image}, vk::AccessFlagBits::eMemoryWrite,
                vk::AccessFlagBits::eHostRead, vk::PipelineStageFlagBits::eAllCommands, vk::PipelineStageFlagBits::eHost);
            views.push_back({nullptr, 0, image});
        } else {
            const uint64_t row = uint64_t(image->getX()) * image->getNumChannels() * image->dataTypeMemorySize();
            if (row > INT32_MAX || row * image->getY() > INT32_MAX)
                throw std::length_error("Texture exceeds host buffer limits");
            auto host = gpu.tensorT<uint8_t>(size_t(row * image->getY()), MemoryType::eHost);
            sequence.record(std::make_shared<CopyTextureToHost>(image, host));
            views.push_back({nullptr, int(row), host});
        }
    }
    // All requested views share a single fence, including mixed mapped/staged inputs.
    submitReadback(true);
    for (auto& view : views) {
        if (view.owner->type() == kp::Memory::Type::eImage) {
            const auto mapped = std::static_pointer_cast<kp::Image>(view.owner)->hostReadView();
            view.pixels = mapped.pixels;
            view.rowBytes = mapped.rowBytes;
        } else {
            view.pixels = view.owner->rawData(); // eHost tensors require HOST_COHERENT memory.
        }
    }
    return views;
}

void PostState::download(const Resources& buffers, bool resumeStage) {
    sequence.record<kp::OpMemoryBarrier>(
        buffers, vk::AccessFlagBits::eShaderWrite, vk::AccessFlagBits::eTransferRead,
        vk::PipelineStageFlagBits::eComputeShader, vk::PipelineStageFlagBits::eTransfer);
    sequence.record<kp::OpSyncLocal>(buffers);
    submitReadback(resumeStage);
}

void PostState::submitReadback(bool resumeStage) {
    const char* stage = gpuTimings ? gpuTimings->stage() : nullptr;
    if (gpuTimings) gpuTimings->endBatch();
    sequence.eval();
    sequence.clear();
    passes.clear();
    if (resumeStage && stage) gpuTimings->begin(stage);
}

} // namespace photon::post
