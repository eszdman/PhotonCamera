#pragma once

#include "HalideBuffer.h"
#include <array>
#include <cstdint>

namespace intalign {
using Pyramid = std::array<Halide::Runtime::Buffer<uint16_t>, 5>;

// Tight, normalized binary16 sensor plane [0,1]. White is at least 1 << 24.
// Coordinates exclude the halo, i.e. (0,0) is the first logical texel.
Pyramid make_pyramid(int w, int h, const uint16_t *normalized_half_bits, uint32_t white_q24);
} // namespace intalign
