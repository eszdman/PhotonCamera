#pragma once
#include <array>
#include <cstdint>

namespace photon { namespace histogram {
// Gallery and post use the same sampling grid, anchored at the first pixel.
inline constexpr int gatherStep = 3;
constexpr int gatherExtent(int length) { return (length + gatherStep - 1) / gatherStep; }

// Synchronous CPU operations. Buffers belong to the caller; row strides are
// in bytes, half values in native byte order (2-byte aligned). Return zero on
// success; on failure discard the output. Counts never include row padding.
// RGB outputs: three concatenated channels, each with `bins` counters (16..16384).
// Gallery: gather pixels at (3*x, 3*y) from the original pitched RGBA8 bitmap.
int rgba8(const void* pixels, int width, int height, int rowBytes, int bins, uint32_t* counts);
// Post: count every pixel of an already gathered rectangle, ignoring alpha.
int rgba8Dense(const void* pixels, int width, int height, int rowBytes, int bins, uint32_t* counts);
int rgba16f(const void* pixels, int width, int height, int rowBytes, int bins,
            const std::array<float, 3>& exposure, float offset, uint32_t* counts);
// Live RAW: 3 x 256 equal-width bins from a dense linear RGBA16F sample grid.
int preview16f(const void* pixels, int width, int height, int rowBytes, uint32_t* counts);
// Serial microPipeline kernels. Scale includes (bins-1); input lane 3 holds
// mean lens gain. No tunable state or settings parser lives in the Halide DSO.
int meterPreview(const uint16_t* linear, int bins, const std::array<float, 3>& scale, uint32_t* counts);
int renderPreview(const uint16_t* linear, const std::array<float, 12>& transform,
                  const std::array<float, 4096>& gamma, const float* curve,
                  const std::array<float, 12>& params, uint8_t* rgba);
// 512 counters: pooled full-resolution RGBA8 base R/G/B then R16F scene luma.
// Both inputs are dense; sceneWidth/sceneHeight describe the stride-3 gather.
int gainmap(const void* base, int baseRowBytes, const void* scene, int sceneRowBytes,
            int width, int height, int sceneWidth, int sceneHeight, uint32_t* counts);
}} // namespace photon::histogram
