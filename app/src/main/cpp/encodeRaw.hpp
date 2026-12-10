#pragma once
#include "halfConvert.h"
#include <cmath>
#include <cstdint>

namespace photon {
// Portable half -> float decode (mirror of f32ToF16) for the scalar path.
static inline float f16ToF32(uint16_t h) {
    uint32_t sign = (h >> 15) & 1u;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t man = h & 0x3FFu;
    float val;
    if (exp == 0) {
        val = (float)man * 5.9604644775390625e-08f; // man * 2^-24
    } else if (exp == 31) {
        val = man ? NAN : (float)INFINITY;
    } else {
        val = (float)((1u << 10) | man);
        for (int e = exp - 25; e > 0; e--) val *= 2.0f;
        for (int e = exp - 25; e < 0; e++) val *= 0.5f;
    }
    return sign ? -val : val;
}

static inline uint16_t encodeSample(uint16_t h, float bl, float wl, float scale) {
    float f = f16ToF32(h);
    if (f < 0.0f || f != f) f = 0.0f; // clamp negatives and NaN
    if (f > 1.0f) f = 1.0f;
    float v = f * scale + bl;
    if (v > wl) v = wl;
    if (v < 0.0f) v = 0.0f;
    return (uint16_t)(v + 0.5f); // round-to-nearest; no LSB dither needed at wl scale
}

inline void encodeRawPlane(const uint16_t* src, uint16_t* dst, int width, int height,
                           float whiteLevel, const float blackLevel[4]) {
    float scale[4];
    for (int c = 0; c < 4; c++) scale[c] = whiteLevel - blackLevel[c];

    for (int row = 0; row < height; row++) {
        const int siteRow = (row & 1) * 2;
        const uint16_t *srcRow = src + (size_t)row * width;
        uint16_t *dstRow = dst + (size_t)row * width;
#if PHOTON_F16_NEON
        const float blPat[4] = {blackLevel[siteRow], blackLevel[siteRow + 1],
                                blackLevel[siteRow], blackLevel[siteRow + 1]};
        const float scPat[4] = {scale[siteRow], scale[siteRow + 1],
                                scale[siteRow], scale[siteRow + 1]};
        const float32x4_t blV = vld1q_f32(blPat);
        const float32x4_t scV = vld1q_f32(scPat);
        const float32x4_t wlV = vdupq_n_f32(whiteLevel);
        const float32x4_t zeroV = vdupq_n_f32(0.0f);
        const float32x4_t halfV = vdupq_n_f32(0.5f);
        int x = 0;
        for (; x + 8 <= width; x += 8) {
            float16x8_t h = vld1q_f16(reinterpret_cast<const float16_t *>(srcRow + x));
            float32x4_t lo = vcvt_f32_f16(vget_low_f16(h));
            float32x4_t hi = vcvt_f32_f16(vget_high_f16(h));
            // vmlaq: v = f*scale + bl; clamp into [0, wl]; round via +0.5 trunc
            lo = vminq_f32(vmaxq_f32(vmlaq_f32(blV, scV, lo), zeroV), wlV);
            hi = vminq_f32(vmaxq_f32(vmlaq_f32(blV, scV, hi), zeroV), wlV);
            uint16x4_t lo16 = vmovn_u32(vcvtq_u32_f32(vaddq_f32(lo, halfV)));
            uint16x4_t hi16 = vmovn_u32(vcvtq_u32_f32(vaddq_f32(hi, halfV)));
            vst1_u16(dstRow + x, lo16);
            vst1_u16(dstRow + x + 4, hi16);
        }
        for (; x < width; x++) {
            int site = siteRow + (x & 1);
            dstRow[x] = encodeSample(srcRow[x], blackLevel[site], whiteLevel, scale[site]);
        }
#else
        for (int x = 0; x < width; x++) {
            int site = siteRow + (x & 1);
            dstRow[x] = encodeSample(srcRow[x], blackLevel[site], whiteLevel, scale[site]);
        }
#endif
    }
}
} // namespace photon
