//
// Created by eszdman on 19.11.2026.
//

#include "PipelineCache.hpp"
#include "ComputeContext.hpp"
#include "EsdShaders.hpp"
#include "PostShaderCatalog.hpp"
#include "Shader.hpp"
#include <algorithm>
#include <array>
#include <bitset>
#include <cstring>
#include <fstream>
#include <kompute/Kompute.hpp>
#include <mutex>
#include <random>
#include <sstream>
#include <stdexcept>
#ifdef __ANDROID__
#include <android/log.h>
#include <cinttypes>
#endif

namespace photon::esd4d {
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
#define ESD_VARIANT(name, family, row) {name, layoutFor<shaders::family>(), row},
#include "esd4d_shader_catalog.inc"
#undef ESD_VARIANT
};

// One snapshot atomically couples the driver's binary and the pipeline keys it contains.
using Bytes = std::vector<uint8_t>;
struct Snapshot {
    std::vector<uint64_t> keys;
    Bytes driver;
};
uint64_t hashBytes(const void *data, size_t size, uint64_t hash = 14695981039346656037ull) {
    const auto *bytes = static_cast<const uint8_t *>(data);
    for (size_t i = 0; i < size; ++i)
        hash = (hash ^ bytes[i]) * 1099511628211ull;
    return hash;
}

std::filesystem::path cacheFile(const std::filesystem::path &dir, const vk::PhysicalDeviceProperties &p) {
    std::ostringstream name;
    name << "esd4d-v1-" << p.vendorID << '-' << p.deviceID << '-' << p.driverVersion << '-' << sizeof(void *)
         << '-' << std::hex << hashBytes(p.pipelineCacheUUID.data(), VK_UUID_SIZE) << ".bin";
    return dir / name.str();
}

constexpr size_t maxCacheBytes = 64 * 1024 * 1024;
Snapshot readSnapshot(const std::filesystem::path &file, const vk::PhysicalDeviceProperties &p) {
    std::ifstream in(file, std::ios::binary | std::ios::ate);
    const auto length = in.tellg();
    if (length < 12 || length > std::streamoff(maxCacheBytes))
        return {};
    Bytes bytes(static_cast<size_t>(length));
    in.seekg(0);
    if (!in.read(reinterpret_cast<char *>(bytes.data()), length))
        return {};
    uint64_t checksum;
    uint32_t count;
    std::memcpy(&checksum, bytes.data(), 8);
    std::memcpy(&count, bytes.data() + 8, 4);
    if (checksum != hashBytes(bytes.data() + 8, bytes.size() - 8) || count > (bytes.size() - 12) / 8)
        return {};
    const auto offset = 12 + size_t(count) * 8;
    VkPipelineCacheHeaderVersionOne header{};
    if (bytes.size() - offset < sizeof(header))
        return {};
    std::memcpy(&header, bytes.data() + offset, sizeof(header));
    if (header.headerSize != sizeof(header) || header.headerVersion != VK_PIPELINE_CACHE_HEADER_VERSION_ONE ||
        header.vendorID != p.vendorID || header.deviceID != p.deviceID ||
        std::memcmp(header.pipelineCacheUUID, p.pipelineCacheUUID.data(), VK_UUID_SIZE))
        return {};
    Snapshot s;
    s.keys.resize(count);
    if (count)
        std::memcpy(s.keys.data(), bytes.data() + 12, count * 8);
    s.driver.assign(bytes.begin() + offset, bytes.end());
    return s;
}

void saveSnapshot(const std::filesystem::path &file, const Snapshot &s) {
    uint32_t count = static_cast<uint32_t>(s.keys.size());
    Bytes bytes(12 + 8 * s.keys.size() + s.driver.size());
    if (bytes.size() > maxCacheBytes)
        throw std::runtime_error("Pipeline cache exceeds size limit");
    std::memcpy(bytes.data() + 8, &count, 4);
    std::memcpy(bytes.data() + 12, s.keys.data(), 8 * count);
    std::memcpy(bytes.data() + 12 + 8 * count, s.driver.data(), s.driver.size());
    auto checksum = hashBytes(bytes.data() + 8, bytes.size() - 8);
    std::memcpy(bytes.data(), &checksum, 8);
    std::filesystem::create_directories(file.parent_path());
    auto tmp = file;
    tmp += "." + std::to_string(std::random_device{}()) + ".tmp";
    try {
        std::ofstream out;
        out.exceptions(std::ios::failbit | std::ios::badbit);
        out.open(tmp, std::ios::binary | std::ios::trunc);
        out.write(reinterpret_cast<const char *>(bytes.data()), bytes.size());
        out.close();
        std::filesystem::rename(tmp, file);
    } catch (...) {
        std::error_code ignored;
        std::filesystem::remove(tmp, ignored);
        throw;
    }
}

// A first capture can arrive while startup is compiling. Seed its separate device from
// the entries already built, even before the final cache file has been published.
class StartupCache {
    static inline std::mutex mutex_;
    static inline const StartupCache* active_ = nullptr;
    const kp::Manager& gpu_;
    const std::filesystem::path file_;
public:
    StartupCache(const kp::Manager& gpu, std::filesystem::path file) : gpu_(gpu), file_(std::move(file)) {
        std::lock_guard<std::mutex> lock(mutex_);
        active_ = this;
    }
    ~StartupCache() {
        std::lock_guard<std::mutex> lock(mutex_);
        active_ = nullptr;
    }
    static Bytes copyFor(const std::filesystem::path& file) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!active_ || active_->file_ != file) return {};
        // The driver's cache is internally synchronized. The lock protects the manager's lifetime.
        return active_->gpu_.pipelineCacheData();
    }
};

Snapshot initialize(kp::Manager &gpu, const std::filesystem::path &directory, bool capture) {
    const auto p = gpu.getDeviceProperties();
    Snapshot s;
    if (!directory.empty()) {
        const auto file = cacheFile(directory, p);
        if (capture) s.driver = StartupCache::copyFor(file);
        if (s.driver.empty()) s = readSnapshot(file, p);
    }
    try {
        gpu.initPipelineCache(s.driver);
    } catch (const vk::SystemError &) {
        if (s.driver.empty())
            throw;
        gpu.initPipelineCache({});
        return {};
    }
    return s;
}
} // namespace

ComputeContext::ComputeContext(const std::filesystem::path &directory, QueuePriority priority)
    : manager_(std::make_unique<kp::Manager>(0, std::vector<uint32_t>{}, std::vector<std::string>{},
                                             priority == QueuePriority::background)) {
    initialize(*manager_, directory, true);
}

std::size_t preparePipelines(const std::filesystem::path &directory) {
    if (directory.empty())
        throw std::invalid_argument("Missing pipeline cache directory");
    static std::mutex preparation;
    const std::lock_guard<std::mutex> lock(preparation);
    kp::Manager gpu;
    auto snapshot = initialize(gpu, directory, false);
    StartupCache active(gpu, cacheFile(directory, gpu.getDeviceProperties()));
    std::vector<uint64_t> current;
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
        const auto spirvHash = hashBytes(code.data(), code.size() * sizeof(code[0]));
        auto key = hashBytes(abi.data(), sizeof(abi), spirvHash);
        if (layout.sampledMask) key = hashBytes(&layout.sampledMask, sizeof(layout.sampledMask), key);
        if (std::find(current.begin(), current.end(), key) != current.end()) return;
        current.push_back(key);
        if (std::find(snapshot.keys.begin(), snapshot.keys.end(), key) != snapshot.keys.end())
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
    const bool useRows = usesRowShaders(gpu);
    for (const auto& variant : variants)
        if (!variant.row || useRows) prepare(variant.name, variant.layout, shader);

    post::forEachPostShader([&](auto pass) {
        using Pass = decltype(pass);
        // Large post parameter blocks are SSBOs, whereas merge uses a UBO.
        constexpr Layout layout{Pass::count + Pass::parameterBuffer, 0,
                                Pass::parameterBuffer ? 0u : unsigned(sizeof(typename Pass::Parameters)), Pass::sampledMask};
        prepare(Pass::asset, layout, [&](const char* name) { return post::shaderWords(halfStorage, name); },
                post::postDescriptors(halfStorage, Pass::halfTexels()));
    });
    if (prepared || current != snapshot.keys) {
        snapshot.keys = std::move(current);
        snapshot.driver = gpu.pipelineCacheData();
        saveSnapshot(cacheFile(directory, gpu.getDeviceProperties()), snapshot);
    }
    return prepared;
}
} // namespace photon::esd4d
