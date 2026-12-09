//
// Created by eszdman on 19.11.2026.
//

#pragma once
#include "halfConvert.h"
#include <cstddef>
#include <algorithm>
#include <thread>
#include <vector>

namespace photon {
// Input and output may alias. Each vector load precedes its corresponding stores.
static inline uint16_t normalizeSample(uint16_t v, float bl, float invScale) {
    float f = ((float)v - bl) * invScale;
    if (f < 0.0f)
        f = 0.0f;
    if (f > 1.0f)
        f = 1.0f;
    return f32ToF16(f);
}

inline float inverseRawRange(float white, float black) {
    const float range = white - black;
    return 1.0f / (range > 1.0f ? range : 1.0f);
}

#if PHOTON_F16_NEON
inline uint16x8_t normalizeRaw8(uint16x8_t samples, float32x4_t black, float32x4_t inv) {
    auto half = [&](uint16x4_t values) {
        const auto raw = vcvtq_f32_u32(vmovl_u16(values));
        const auto norm = vmulq_f32(vsubq_f32(raw, black), inv);
        return f32x4ToF16x4(vminq_f32(vmaxq_f32(norm, vdupq_n_f32(0)), vdupq_n_f32(1)));
    };
    return vcombine_u16(half(vget_low_u16(samples)), half(vget_high_u16(samples)));
}
#endif

// Per-thread row-band budget for the parallel loops below. Worker threads
// that already run in parallel (alignment) set this to 1 so nested row
// parallelism does not oversubscribe the cores.
inline int& normalizeRowThreads() {
    thread_local int threads = 4;
    return threads;
}

// Runs fn(begin, end) over row bands of [0, rows) across threads; bands
// write disjoint rows with identical per-row math (bit-identical results).
template <class Fn>
inline void parallelNormalizeBands(int rows, Fn&& fn) {
    const int threads = std::max(1, std::min(4, normalizeRowThreads()));
    if (rows < 64) {
        fn(0, rows);
        return;
    }
    std::vector<std::thread> pool;
    pool.reserve(threads - 1);
    for (int t = 1; t < threads; ++t) {
        const int begin = rows * t / threads;
        const int end = rows * (t + 1) / threads;
        pool.emplace_back([begin, end, &fn]() { fn(begin, end); });
    }
    fn(0, rows / threads);
    for (auto& thread : pool) thread.join();
}

inline void normalizeRawPlane(const uint16_t* src, uint16_t* dst, int width, int height, float whiteLevel,
                              const float blackLevel[4]) {
    // Per-site inverse scale; guard against broken metadata (wl <= bl).
    float invScale[4];
    for (int c = 0; c < 4; c++) {
        invScale[c] = inverseRawRange(whiteLevel, blackLevel[c]);
    }

    parallelNormalizeBands(height, [&](int rowBegin, int rowEnd) {
    for (int row = rowBegin; row < rowEnd; row++) {
        const int siteRow = (row & 1) * 2;
        const uint16_t* srcRow = src + (size_t)row * width;
        uint16_t* dstRow = dst + (size_t)row * width;
#if PHOTON_F16_NEON
        // Sites alternate (bl0, bl1) on even rows and (bl2, bl3) on odd rows;
        // a 4-lane {a,b,a,b} vector covers 4 consecutive pixels.
        const float blPat[4] = {blackLevel[siteRow], blackLevel[siteRow + 1], blackLevel[siteRow],
                                blackLevel[siteRow + 1]};
        const float invPat[4] = {invScale[siteRow], invScale[siteRow + 1], invScale[siteRow],
                                 invScale[siteRow + 1]};
        const float32x4_t blV = vld1q_f32(blPat);
        const float32x4_t invV = vld1q_f32(invPat);
        int x = 0;
        for (; x + 8 <= width; x += 8) {
            uint16x8_t v = vld1q_u16(srcRow + x);
            vst1q_u16(dstRow + x, normalizeRaw8(v, blV, invV));
        }
        for (; x < width; x++) {
            int site = siteRow + (x & 1);
            dstRow[x] = normalizeSample(srcRow[x], blackLevel[site], invScale[site]);
        }
#else
        for (int x = 0; x < width; x++) {
            int site = siteRow + (x & 1);
            dstRow[x] = normalizeSample(srcRow[x], blackLevel[site], invScale[site]);
        }
#endif
    }
    });
}

} // namespace photon
