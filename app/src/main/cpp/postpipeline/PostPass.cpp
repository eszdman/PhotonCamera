//
// Created by eszdman on 21.11.2026.
//

#include "PostPass.hpp"
#include <cmrc/cmrc.hpp>
#include <cstring>
#include <sstream>
CMRC_DECLARE(post);

namespace photon::post {
std::string postImageReport(const kp::Manager& gpu) {
    const auto p = gpu.getDeviceProperties();
    const auto& l = p.limits;
    std::ostringstream out;
    out << "VulkanPost gpu=" << p.deviceName.data() << " vendor=0x" << std::hex << p.vendorID
        << " device=0x" << p.deviceID << " driver=0x" << p.driverVersion << std::dec
        << " api=" << VK_VERSION_MAJOR(p.apiVersion) << '.' << VK_VERSION_MINOR(p.apiVersion)
        << '.' << VK_VERSION_PATCH(p.apiVersion) << " supportsHalfImages=" << gpu.supportsHalfImages()
        << " maxImage2D=" << l.maxImageDimension2D << " maxStageResources=" << l.maxPerStageResources
        << " (stage/set) samplers=" << l.maxPerStageDescriptorSamplers << '/' << l.maxDescriptorSetSamplers
        << " sampledImages=" << l.maxPerStageDescriptorSampledImages << '/' << l.maxDescriptorSetSampledImages
        << " storageImages=" << l.maxPerStageDescriptorStorageImages << '/' << l.maxDescriptorSetStorageImages;
    try {
        // Kompute exposes the selected device's properties, not its physical handle.
        for (auto device : gpu.listDevices()) {
            const auto props = device.getProperties();
            if (props.vendorID != p.vendorID || props.deviceID != p.deviceID || props.driverVersion != p.driverVersion)
                continue;
            const bool extended = device.getFeatures().shaderStorageImageExtendedFormats;
            out << " shaderStorageImageExtendedFormats=" << extended;
            if (l.maxPerStageDescriptorSamplers < 8 || l.maxDescriptorSetSamplers < 8) out << " missing=samplers>=8";
            // Mirror the optimal-tiling requirements used by Kompute's supportsHalfImages gate.
            auto format = [&](const char* name, vk::Format f, bool linear) {
                using Flag = vk::FormatFeatureFlagBits;
                const auto flags = device.getFormatProperties(f).optimalTilingFeatures;
                out << ' ' << name << "=0x" << std::hex << static_cast<VkFormatFeatureFlags>(flags) << std::dec;
                if (f == vk::Format::eR16G16Sfloat) return; // Diagnostic only.
                const bool storage = f != vk::Format::eR16Sfloat;
                if (!(flags & Flag::eSampledImage)) out << "-sampled";
                if (storage && !(flags & Flag::eStorageImage)) out << "-storage";
                if (storage && !(flags & Flag::eTransferSrc)) out << "-transferSrc";
                if (!(flags & Flag::eTransferDst)) out << "-transferDst";
                if (linear && !(flags & Flag::eSampledImageFilterLinear)) out << "-linearFilter";
            };
            format("R16F", vk::Format::eR16Sfloat, true);
            format("RG16F", vk::Format::eR16G16Sfloat, true);
            format("RGBA16F", vk::Format::eR16G16B16A16Sfloat, true);
            format("R32UI", vk::Format::eR32Uint, false);
            format("R32F", vk::Format::eR32Sfloat, false);
            const auto features = device.getFormatProperties(vk::Format::eR32Sfloat).optimalTilingFeatures;
            out << " r32fLinear=" << bool(features & vk::FormatFeatureFlagBits::eSampledImageFilterLinear);
            format("RGBA32F", vk::Format::eR32G32B32A32Sfloat, false);
            return out.str();
        }
        out << " physical device not found";
    } catch (const vk::SystemError& error) {
        out << " capability query failed: " << error.what();
    }
    return out.str();
}

void requirePostImages(const kp::Manager& gpu) {
    if (!gpu.supportsHalfImages())
        throw std::runtime_error("Vulkan device lacks the sampled and storage image support required for post-processing: "
                                 + postImageReport(gpu));
}

bool fitsPostImage(const vk::PhysicalDeviceLimits& limits, Size size) {
    return size.x > 0 && size.y > 0 &&
           unsigned(size.x) <= limits.maxImageDimension2D && unsigned(size.y) <= limits.maxImageDimension2D;
}

std::vector<uint32_t> shaderWords(const char* shader) {
    const auto file = cmrc::post::get_filesystem().open(std::string(shader) + ".spv");
    std::vector<uint32_t> words(file.size() / sizeof(uint32_t));
    std::memcpy(words.data(), file.begin(), file.size());
    return words;
}

void TilePasses::prepare(const char* shader, const kp::Workgroup& groups, Resources resources, const ImageBindings& images) {
    auto algorithm = postAlgorithm(gpu_, resources, shaderWords(shader), groups, std::vector{Tile{}}, images);
    passes_.push_back({std::move(resources), std::move(algorithm)});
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
