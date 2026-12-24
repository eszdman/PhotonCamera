//
// Created by eszdman on 19.11.2026.
//

#pragma once

#include <cstddef>
#include <cstdint>
#include <filesystem>
#include <functional>
#include <vector>

namespace kp { class Manager; }

namespace photon::gpu {
uint64_t hashBytes(const void* data, size_t size, uint64_t hash = 14695981039346656037ull);
void initializePipelineCache(kp::Manager&, const std::filesystem::path& directory);

// Compile missing pipelines on a dedicated device and persist the resulting keys and driver cache.
using PreparePipelines = std::function<size_t(kp::Manager&, const std::vector<uint64_t>&, std::vector<uint64_t>&)>;
size_t warmPipelineCache(const std::filesystem::path& directory, const PreparePipelines& prepare);
} // namespace photon::gpu
