#pragma once
#include <cstddef>
#include <cstdint>
#include <memory>

// Keep ncnn and its allocations in the library that owns the model.
// L0 points to logical (0,0) of the matcher's raw/2 guide. XY vectors
// are interleaved in raw/2 pixel units on the coarse and dense grids.
struct RefineNet;
struct AAssetManager;
extern "C" {
// Load the graph and weights before the Android burst worker starts.
bool refine_net_load(AAssetManager* assets) noexcept;
RefineNet* refine_net_create(int width, int height, int stride, const void* base, bool q3) noexcept;
void refine_net_destroy(RefineNet* net) noexcept;
bool refine_net_run(const RefineNet* net, const void* alt, int stride,
                    const float* seed, std::size_t seedCount, float* dense, std::size_t denseCount) noexcept;
}
struct RefineNetDeleter {
    void operator()(RefineNet* net) const noexcept { refine_net_destroy(net); }
};
using RefineNetPtr = std::unique_ptr<RefineNet, RefineNetDeleter>;
