//
// Created by eszdman on 19.11.2026.
//

#include "PreparePipelines.hpp"
#include "framework/kompute/PipelineCache.hpp"
#include "esd4d/Shader.hpp"
#include "EsdShaders.hpp"
#include "PostShaderCatalog.hpp"
#include <algorithm>
#include <array>
#include <map>
#ifdef __ANDROID__
#include <android/log.h>
#include <cinttypes>
#endif

namespace photon {
namespace {
struct Layout {
    unsigned bindings, uniforms, pushBytes;
};

template <class Shader> constexpr Layout layoutFor() {
    return {Shader::count, unsigned(Shader::uniform), Shader::uniform ? 0u : unsigned(sizeof(typename Shader::Parameters))};
}

struct Variant {
    const char* name;
    Layout layout;
    bool row;
    post::ImageBindings (*images)();
};
constexpr Variant variants[] = {
#define ESD_VARIANT(name, family, row) {name, layoutFor<esd4d::shaders::family>(), row, &esd4d::shaders::family::imageBindings},
#include "esd4d_shader_catalog.inc"
#undef ESD_VARIANT
};

std::shared_ptr<kp::Image> dummyPostImage(kp::Manager& gpu, vk::Format format) {
    using Type = kp::Memory::DataTypes;
    switch (format) {
    case vk::Format::eR16Sfloat: return gpu.sampledR16f(1, 1);
    case vk::Format::eR16G16B16A16Sfloat: return gpu.postImage(1, 1, 4, Type::eUnsignedShort);
    case vk::Format::eR32Sfloat: return gpu.postImage(1, 1, 1, Type::eFloat);
    case vk::Format::eR32G32B32A32Sfloat: return gpu.postImage(1, 1, 4, Type::eFloat);
    case vk::Format::eR32Uint: return gpu.postImage(1, 1, 1, Type::eUnsignedInt);
    default: throw std::logic_error("Unknown post shader image format");
    }
}

size_t prepareShaders(kp::Manager& gpu, const std::vector<uint64_t>& cached, std::vector<uint64_t>& current) {
    std::shared_ptr<kp::Tensor> storage, uniform;
    std::map<vk::Format, std::shared_ptr<kp::Image>> dummyImages;
    const auto limits = gpu.getDeviceProperties().limits;
    std::size_t prepared = 0;
    auto prepare = [&](const char* name, Layout layout, auto load, const post::ImageBindings& images = {}) {
        const unsigned storageImages = std::count_if(images.begin(), images.end(), [](const auto& b) {
            return b.type == vk::DescriptorType::eStorageImage;
        });
        const unsigned sampledImages = images.size() - storageImages;
        const unsigned bufferCount = layout.bindings - images.size();
        if (bufferCount > limits.maxPerStageDescriptorStorageBuffers ||
            bufferCount > limits.maxDescriptorSetStorageBuffers ||
            sampledImages > limits.maxPerStageDescriptorSamplers || sampledImages > limits.maxDescriptorSetSamplers ||
            sampledImages > limits.maxPerStageDescriptorSampledImages || sampledImages > limits.maxDescriptorSetSampledImages ||
            storageImages > limits.maxPerStageDescriptorStorageImages || storageImages > limits.maxDescriptorSetStorageImages ||
            layout.bindings + layout.uniforms > limits.maxPerStageResources ||
            layout.pushBytes > limits.maxPushConstantsSize)
            return;
        auto code = load(name);
        std::array<unsigned, 3> abi{layout.bindings, layout.uniforms, layout.pushBytes};
        const auto spirvHash = gpu::hashBytes(code.data(), code.size() * sizeof(code[0]));
        auto key = gpu::hashBytes(abi.data(), sizeof(abi), spirvHash);
        if (std::find(current.begin(), current.end(), key) != current.end()) return;
        current.push_back(key);
        if (std::find(cached.begin(), cached.end(), key) != cached.end())
            return;
        if (bufferCount && !storage)
            storage = gpu.tensorT<uint32_t>(4);
        post::Resources resources(layout.bindings, storage);
        for (const auto& b : images) {
            auto& image = dummyImages[b.format];
            if (!image) image = dummyPostImage(gpu, b.format);
            resources[b.slot] = image;
        }
        if (layout.uniforms) {
            uint32_t zero = 0;
            if (!uniform)
                uniform = gpu.tensor(&zero, 1, sizeof(zero), kp::Memory::DataTypes::eCustom,
                                     kp::Memory::MemoryTypes::eDevice, true);
            resources.push_back(uniform);
        }
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_INFO, "PhotonPipeline", "Begin %s spv=%016" PRIx64, name, spirvHash);
#endif
        post::postAlgorithm(gpu, resources, code, {1, 1, 1}, std::vector<uint32_t>(layout.pushBytes / 4), images);
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_INFO, "PhotonPipeline", "Ready %s spv=%016" PRIx64, name, spirvHash);
#endif
        ++prepared;
    };
    const bool useRows = esd4d::usesRowShaders(gpu);
    for (const auto& variant : variants) {
        if (variant.row && !useRows) continue;
        // Merge does not require the linear samplers used by PostPipeline.
        prepare(variant.name, variant.layout, esd4d::shader, variant.images());
    }

    if (gpu.supportsHalfImages()) {
        post::forEachPostShader([&](auto pass) {
            using Pass = decltype(pass);
            // Large post parameter blocks are SSBOs, whereas merge uses a UBO.
            constexpr Layout layout{Pass::count + Pass::parameterBuffer, 0,
                                    Pass::parameterBuffer ? 0u : unsigned(sizeof(typename Pass::Parameters))};
            prepare(Pass::asset, layout, post::shaderWords, Pass::imageBindings());
        });
    }
    return prepared;
}
} // namespace

std::size_t preparePipelines(const std::filesystem::path& directory, std::string* postReport) {
    return gpu::warmPipelineCache(directory, [postReport](kp::Manager& gpu, const auto& cached, auto& current) {
        if (postReport) *postReport = post::postImageReport(gpu);
        return prepareShaders(gpu, cached, current);
    });
}
} // namespace photon
