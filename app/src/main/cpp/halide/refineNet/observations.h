#pragma once
#include <cstddef>
#include <cstdint>
#include <vector>

namespace halide_align {
// L0 comes directly from the matcher, with one populated data pointer.
// Stride is in elements. Q3 values span 0..2040. Pointers address logical (0,0).
struct MatcherL0Plane {
    int width, height, row_stride;
    const uint8_t *u8;
    const uint16_t *q3;
};
struct L0Reference {
    explicit L0Reference(MatcherL0Plane plane);
    int width, height;
    bool precise;
    std::vector<uint16_t> sums;
};
void observe_l0(const L0Reference &base, MatcherL0Plane alt, const float *seed, float *features,
                std::size_t channel_stride, float *anchors, int threads);
} // namespace halide_align
