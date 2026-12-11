#pragma once
#include "postpipeline/PostState.hpp"

namespace photon::post {
// Vulkan texture adapters for the shared Halide histogram kernels. The frame
// supplies synchronized texture reads; the sampled plane is always explicit.
std::vector<uint32_t> rgbHistogram(PostState& frame, const Rgba& input, int bins,
                                   std::array<float, 3> exposure, float offset = 0);
std::vector<uint32_t> rgbHistogram(PostState& frame, const Sdr& input, int bins);
std::array<uint32_t, 512> gainmapHistogram(PostState& frame, const Sdr& base, const Scalar& scene);
} // namespace photon::post
