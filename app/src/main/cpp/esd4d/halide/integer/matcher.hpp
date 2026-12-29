#pragma once
#include "pyramid.hpp"
#include <vector>

namespace intalign {
// Normalized binary16 samples, double noise and float multiplier passed as raw bits.
// The Q3 pyramid is also usable by the original kernel for unsupported frames.
std::vector<float> estimate(Pyramid &reference, int w, int h, const uint16_t *pixels, uint32_t multiplier_bits,
                            uint64_t shot_bits, uint64_t read_bits);
} // namespace intalign
