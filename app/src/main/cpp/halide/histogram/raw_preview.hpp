#pragma once

#include "../../halfConvert.h"
#include "../../packedRaw.hpp"
#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>

namespace photon::preview {
inline constexpr int width = 320, height = 240;

struct Input {
    const uint8_t* data;
    size_t bytes;
    int width, height, rowBytes, pixelBytes, bits, cfa;
    int left, top, right, bottom; // Exclusive end, in buffer coordinates.
    std::array<float, 4> black;  // TL, TR, BL, BR at buffer origin, in sample units.
    int white;
    const float* shading = nullptr; // Optional dense gains in gather lane order.
};

struct ShadingMap {
    const float* gains; // Camera2: row-major R, G on even rows, G on odd rows, B.
    int columns, rows;
    // Pre-correction active array expressed in full RAW buffer coordinates.
    float firstX, firstY, lastX, lastY;
};

namespace detail {
// A pair of adjacent pixel centers has its midpoint on an integer boundary.
// Round each grid center to that boundary, keeping both pixels inside the crop.
struct Pair { int red, blue; };
inline Pair pairAt(int i, int count, int start, int end, int redParity) {
    const int offset = int((int64_t(2 * i + 1) * (end - start) + count) / (2 * count));
    const int first = start + std::clamp(offset, 1, end - start - 1) - 1;
    const int swap = (first ^ redParity) & 1;
    return {first + swap, first + 1 - swap};
}

struct Tap { int lo, hi; float weight; };
inline Tap mapTap(int site, float first, float last, int nodes) {
    float pos = std::clamp((site - first) / (last - first), 0.f, 1.f) * (nodes - 1);
    int lo = int(pos);
    return {lo, std::min(lo + 1, nodes - 1), pos - lo};
}

inline float sampleGain(const ShadingMap& map, Tap x, Tap y, int c) {
    auto row = [&](int j) {
        auto* src = map.gains + j * map.columns * 4 + c;
        return src[4 * x.lo] + x.weight * (src[4 * x.hi] - src[4 * x.lo]);
    };
    float top = row(y.lo);
    return top + y.weight * (row(y.hi) - top);
}

template<int bits>
inline uint16_t readSite(const uint8_t* row, int x, int pixelBytes) {
    if constexpr (bits != 0) return packedSensorSample(row, x, bits);
    uint16_t sample;
    std::memcpy(&sample, row + size_t(x) * pixelBytes, sizeof(sample));
    return sample;
}

template<int bits>
inline void gather(const Input& in, uint16_t* out) {
    // Android CFA 0..3 is the red site's index. XOR maps the other sites
    // relative to red. Group R, Gr, B, Gb so the RGB result needs no shuffle.
    const int r = in.cfa;
    const float black[] = {in.black[r], in.black[r ^ 1], in.black[r ^ 3], in.black[r ^ 2]};
    float scale[4];
    for (int i = 0; i < 4; ++i) scale[i] = 1.f / (in.white - black[i]);
    const float* gains = in.shading;
    Pair columns[width];
    for (int x = 0; x < width; ++x) columns[x] = pairAt(x, width, in.left, in.right, r & 1);
    for (int y = 0; y < height; ++y) {
        const Pair rows = pairAt(y, height, in.top, in.bottom, r >> 1);
        const auto* red = in.data + size_t(rows.red) * in.rowBytes;
        const auto* blue = in.data + size_t(rows.blue) * in.rowBytes;
        for (const Pair col : columns) {
            const uint16_t raw[] = {readSite<bits>(red, col.red, in.pixelBytes),
                                    readSite<bits>(red, col.blue, in.pixelBytes),
                                    readSite<bits>(blue, col.blue, in.pixelBytes),
                                    readSite<bits>(blue, col.red, in.pixelBytes)};
            // Preserve luminance gain separately: capture restores it *after*
            // metering and the color transform. HUD counts ignore this lane.
            const float lens = gains ? (gains[0] + (gains[1] + gains[3]) * .5f + gains[2]) / 3.f : 1.f;
#if PHOTON_F16_NEON
            const auto samples = vcvtq_f32_u32(vmovl_u16(vld1_u16(raw)));
            auto v = vmulq_f32(vsubq_f32(samples, vld1q_f32(black)), vld1q_f32(scale));
            v = vminq_f32(vmaxq_f32(v, vdupq_n_f32(0.f)), vdupq_n_f32(1.f));
            // Clip sensor codes before correction. Preserve corrected values
            // above 1 for development; only the histogram saturates its last bin.
            if (gains) v = vmulq_f32(v, vld1q_f32(gains));
            const float green = (vgetq_lane_f32(v, 1) + vgetq_lane_f32(v, 3)) * .5f;
            v = vsetq_lane_f32(green, v, 1);
            vst1_u16(out, f32x4ToF16x4(vsetq_lane_f32(lens, v, 3)));
#else
            float v[4];
            for (int i = 0; i < 4; ++i)
                v[i] = std::clamp((raw[i] - black[i]) * scale[i], 0.f, 1.f);
            if (gains) for (int i = 0; i < 4; ++i) v[i] *= gains[i];
            out[0] = f32ToF16(v[0]);
            out[1] = f32ToF16((v[1] + v[3]) * .5f);
            out[2] = f32ToF16(v[2]);
            out[3] = f32ToF16(lens);
#endif
            if (gains) gains += 4;
            out += 4;
        }
    }
}
} // namespace detail

// Rebuild only when the lens map or RAW crop changes. Sample the same sites
// as gather(), including odd crop origins and the two distinct green rows.
inline bool prepareShading(const ShadingMap& map, int cfa, int left, int top,
                           int right, int bottom, float* dst) {
    using namespace detail;
    if (!dst || !map.gains || map.columns < 1 || map.columns > 64 || map.rows < 1 || map.rows > 64 ||
        !(map.lastX > map.firstX && map.lastY > map.firstY) ||
        cfa < 0 || cfa > 3 || left < 0 || top < 0 || right < left || bottom < top ||
        right - left < 2 || bottom - top < 2) return false;
    for (int i = 0; i < 4 * map.columns * map.rows; ++i)
        if (!(map.gains[i] >= 1.f && map.gains[i] <= 64.f)) return false;
    Tap xr[width], xb[width];
    for (int x = 0; x < width; ++x) {
        Pair col = pairAt(x, width, left, right, cfa & 1);
        xr[x] = mapTap(col.red, map.firstX, map.lastX, map.columns);
        xb[x] = mapTap(col.blue, map.firstX, map.lastX, map.columns);
    }
    for (int y = 0; y < height; ++y) {
        Pair row = pairAt(y, height, top, bottom, cfa >> 1);
        Tap yr = mapTap(row.red, map.firstY, map.lastY, map.rows);
        Tap yb = mapTap(row.blue, map.firstY, map.lastY, map.rows);
        for (int x = 0; x < width; ++x) {
            *dst++ = sampleGain(map, xr[x], yr, 0);
            *dst++ = sampleGain(map, xb[x], yr, 1 + (row.red & 1));
            *dst++ = sampleGain(map, xb[x], yb, 3);
            *dst++ = sampleGain(map, xr[x], yb, 1 + (row.blue & 1));
        }
    }
    return true;
}

// Borrow the input only for this call. The caller supplies width*height*4
// non-overlapping half words. No writes on failure; no final row padding needed.
inline bool prepare(const Input& in, uint16_t* rgbaHalf) {
    if (!in.data || !rgbaHalf || in.cfa < 0 || in.cfa > 3 || in.rowBytes <= 0 ||
        in.left < 0 || in.top < 0 || in.right < in.left || in.bottom < in.top ||
        in.right > in.width || in.bottom > in.height ||
        in.right - in.left < 2 || in.bottom - in.top < 2) return false;
    uint64_t row;
    if (in.bits == 0) {
        if (in.pixelBytes < 2 || in.white > 65535) return false;
        row = uint64_t(in.width - 1) * in.pixelBytes + 2;
    } else {
        if (!isCameraRaw(in.bits) || in.pixelBytes != 0 || in.width % 4 ||
            in.white >= (1 << in.bits)) return false;
        row = uint64_t(in.width) * in.bits / 8;
    }
    if (row > uint64_t(in.rowBytes) || uint64_t(in.height - 1) * in.rowBytes + row > in.bytes)
        return false;
    for (float b : in.black) if (!(b >= 0.f && b < in.white)) return false;
    switch (in.bits) {
        case 0: detail::gather<0>(in, rgbaHalf); break;
        case 10: detail::gather<10>(in, rgbaHalf); break;
        case 12: detail::gather<12>(in, rgbaHalf); break;
        case 14: detail::gather<14>(in, rgbaHalf); break;
        default: return false;
    }
    return true;
}
} // namespace photon::preview
