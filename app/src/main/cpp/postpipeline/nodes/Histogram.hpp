#pragma once
#include "postpipeline/PostState.hpp"

namespace photon::post {
// Consume the dense samples from the immediately preceding GatherHistogram node.
std::vector<uint32_t> rgbHistogram(PostState& frame, int bins, std::array<float, 3> exposure, float offset = 0);
std::vector<uint32_t> sdrHistogram(PostState& frame, int bins);
std::array<uint32_t, 512> gainmapHistogram(PostState& frame);
} // namespace photon::post
