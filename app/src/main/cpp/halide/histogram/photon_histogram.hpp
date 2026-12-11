#pragma once
#include <array>
#include <cstdint>

namespace photon { namespace histogram {
// Synchronous CPU operations. Buffers belong to the caller; row strides are
// in bytes, half values in native byte order (2-byte aligned). Return zero on
// success; on failure discard the output. Counts never include row padding.
// RGB outputs: three concatenated channels, each with `bins` counters (16..16384).
int rgba8(const void* pixels, int width, int height, int rowBytes, int bins, uint32_t* counts);
int rgba16f(const void* pixels, int width, int height, int rowBytes, int bins,
            const std::array<float, 3>& exposure, float offset, uint32_t* counts);
// 512 counters: pooled full-resolution base R/G/B then stride-three scene R16F luma.
int gainmap(const void* base, int baseRowBytes, const void* scene, int sceneRowBytes,
            int width, int height, uint32_t* counts);
}} // namespace photon::histogram
