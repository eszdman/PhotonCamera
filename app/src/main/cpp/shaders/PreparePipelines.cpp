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
#include <bitset>
#ifdef __ANDROID__
#include <android/log.h>
#include <cinttypes>
#endif

namespace photon {
namespace {
struct Layout {
    unsigned bindings, uniforms, pushBytes;
    unsigned sampledMask = 0;
};

template <class Shader> constexpr Layout layoutFor() {
    return {Shader::count, unsigned(Shader::uniform), Shader::uniform ? 0u : unsigned(sizeof(typename Shader::Parameters))};
}

struct Variant {
    const char* name;
    Layout layout;
    bool row;
};
constexpr Variant variants[] = {
#define ESD_VARIANT(name, family, row) {name, layoutFor<esd4d::shaders::family>(), row},
#include "esd4d_shader_catalog.inc"
#undef ESD_VARIANT
};

size_t prepareShaders(kp::Manager& gpu, const std::vector<uint64_t>& cached, std::vector<uint64_t>& current) {
    std::shared_ptr<kp::Tensor> storage, uniform;
    std::shared_ptr<kp::Image> sampled;
    const auto limits = gpu.getDeviceProperties().limits;
    std::size_t prepared = 0;
    const auto halfStorage = post::postStorage(gpu);
    auto prepare = [&](const char* name, Layout layout, auto load, const post::HalfTexels& texels = {}) {
        const unsigned samplerCount = std::bitset<32>(layout.sampledMask).count();
        const unsigned storageTexels = std::count_if(texels.begin(), texels.end(), [](const auto& b) {
            return b.type == vk::DescriptorType::eStorageTexelBuffer || b.type == vk::DescriptorType::eStorageImage;
        });
        const unsigned sampledImages = samplerCount + texels.size() - storageTexels;
        const unsigned samplers = halfStorage == post::HalfStorage::image ? sampledImages : samplerCount;
        const unsigned bufferCount = layout.bindings - samplerCount - texels.size();
        if (bufferCount > limits.maxPerStageDescriptorStorageBuffers ||
            bufferCount > limits.maxDescriptorSetStorageBuffers ||
            samplers > limits.maxPerStageDescriptorSamplers || samplers > limits.maxDescriptorSetSamplers ||
            sampledImages > limits.maxPerStageDescriptorSampledImages || sampledImages > limits.maxDescriptorSetSampledImages ||
            storageTexels > limits.maxPerStageDescriptorStorageImages || storageTexels > limits.maxDescriptorSetStorageImages ||
            layout.bindings + layout.uniforms > limits.maxPerStageResources ||
            layout.pushBytes > limits.maxPushConstantsSize)
            return;
        auto code = load(name);
        std::array<unsigned, 3> abi{layout.bindings, layout.uniforms, layout.pushBytes};
        const auto spirvHash = gpu::hashBytes(code.data(), code.size() * sizeof(code[0]));
        auto key = gpu::hashBytes(abi.data(), sizeof(abi), spirvHash);
        if (layout.sampledMask) key = gpu::hashBytes(&layout.sampledMask, sizeof(layout.sampledMask), key);
        if (std::find(current.begin(), current.end(), key) != current.end()) return;
        current.push_back(key);
        if (std::find(cached.begin(), cached.end(), key) != cached.end())
            return;
        if (!storage)
            storage = gpu.tensorT<uint32_t>(4);
        std::vector<std::shared_ptr<kp::Memory>> bindings(layout.bindings, storage);
        if (layout.sampledMask) {
            if (!sampled) sampled = gpu.sampledR16f(1, 1);
            for (unsigned i = 0; i < layout.bindings; ++i)
                if (layout.sampledMask & (1u << i)) bindings[i] = sampled;
        }
        if (halfStorage == post::HalfStorage::image) {
            for (const auto& b : texels) {
                unsigned channels = b.format == vk::Format::eR16Sfloat ? 1 :
                    b.format == vk::Format::eR16G16Sfloat ? 2 : 4;
                bindings[b.slot] = gpu.halfImage(1, 1, channels);
            }
        }
        if (layout.uniforms) {
            uint32_t zero = 0;
            if (!uniform)
                uniform = gpu.tensor(&zero, 1, sizeof(zero), kp::Memory::DataTypes::eCustom,
                                     kp::Memory::MemoryTypes::eDevice, true);
            bindings.push_back(uniform);
        }
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_INFO, "PhotonPipeline", "Begin %s spv=%016" PRIx64, name, spirvHash);
#endif
        post::postAlgorithm(gpu, bindings, code, {1, 1, 1},
                            std::vector<uint32_t>(layout.pushBytes / 4), texels, halfStorage);
#ifdef __ANDROID__
        __android_log_print(ANDROID_LOG_INFO, "PhotonPipeline", "Ready %s spv=%016" PRIx64, name, spirvHash);
#endif
        ++prepared;
    };
    const bool useRows = esd4d::usesRowShaders(gpu);
    for (const auto& variant : variants)
        if (!variant.row || useRows) prepare(variant.name, variant.layout, esd4d::shader);

    post::forEachPostShader([&](auto pass) {
        using Pass = decltype(pass);
        // Large post parameter blocks are SSBOs, whereas merge uses a UBO.
        constexpr Layout layout{Pass::count + Pass::parameterBuffer, 0,
                                Pass::parameterBuffer ? 0u : unsigned(sizeof(typename Pass::Parameters)), Pass::sampledMask};
        prepare(Pass::asset, layout, [&](const char* name) { return post::shaderWords(halfStorage, name); },
                post::postDescriptors(halfStorage, Pass::halfTexels()));
    });
    return prepared;
}
} // namespace

std::size_t preparePipelines(const std::filesystem::path& directory) {
    return gpu::warmPipelineCache(directory, prepareShaders);
}
} // namespace photon
