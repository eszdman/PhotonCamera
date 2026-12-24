//
// Created by eszdman on 19.11.2026.
//

#include "PipelineCache.hpp"
#include <cstring>
#include <fstream>
#include <kompute/Kompute.hpp>
#include <mutex>
#include <random>
#include <sstream>
#include <stdexcept>

namespace photon::gpu {
uint64_t hashBytes(const void *data, size_t size, uint64_t hash) {
    const auto *bytes = static_cast<const uint8_t *>(data);
    for (size_t i = 0; i < size; ++i)
        hash = (hash ^ bytes[i]) * 1099511628211ull;
    return hash;
}

namespace {
// One snapshot atomically couples the driver's binary and the pipeline keys it contains.
using Bytes = std::vector<uint8_t>;
struct Snapshot {
    std::vector<uint64_t> keys;
    Bytes driver;
};
std::filesystem::path cacheFile(const std::filesystem::path &dir, const vk::PhysicalDeviceProperties &p) {
    std::ostringstream name;
    name << "vulkan-v1-" << p.vendorID << '-' << p.deviceID << '-' << p.driverVersion << '-' << sizeof(void *)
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

void initializePipelineCache(kp::Manager& gpu, const std::filesystem::path& directory) {
    initialize(gpu, directory, true);
}

std::size_t warmPipelineCache(const std::filesystem::path& directory, const PreparePipelines& prepare) {
    if (directory.empty())
        throw std::invalid_argument("Missing pipeline cache directory");
    static std::mutex preparation;
    const std::lock_guard<std::mutex> lock(preparation);
    kp::Manager gpu;
    auto snapshot = initialize(gpu, directory, false);
    StartupCache active(gpu, cacheFile(directory, gpu.getDeviceProperties()));
    std::vector<uint64_t> current;
    const auto prepared = prepare(gpu, snapshot.keys, current);
    if (prepared || current != snapshot.keys) {
        snapshot.keys = std::move(current);
        snapshot.driver = gpu.pipelineCacheData();
        saveSnapshot(cacheFile(directory, gpu.getDeviceProperties()), snapshot);
    }
    return prepared;
}
} // namespace photon::gpu
