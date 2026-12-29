#pragma once

#include <algorithm>
#include <array>
#include <cstdint>
#include <memory>
#include <utility>
#include <cstring>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace photon::microPipeline {
// Initial.postlut: blue slices in row-major tiles, red across, green down.
// Retain the decoder's RGBA8 allocation; no second copy of a 4096² texture.
class PostLut {
    struct Axis {
        int red, green, blue0, blue1;
        unsigned fraction;
    };
    std::array<Axis, 256> axis{};
    std::shared_ptr<uint8_t> pixels;
    int stride = 0;

    static int tilesFor(int side) {
        for (int n = 2; n <= 16; ++n) if (n * n * n == side) return n;
        return 0;
    }

public:
    static bool validSize(int w, int h) { return w == h && tilesFor(w) != 0; }
    PostLut() = default;
    PostLut(std::shared_ptr<uint8_t> rgba, int w, int h) {
        if (!rgba || !validSize(w, h)) return;
        pixels = std::move(rgba);
        stride = 4 * w;
        // Match postCapture's premultiplied UNORM upload, ignoring table alpha
        // afterwards. The viewfinder image itself always stays opaque.
        for (int i = 0; i < stride * h; i += 4) {
            auto* p = pixels.get() + i;
            if (p[3] != 255) for (int c = 0; c < 3; ++c) p[c] = (p[c] * p[3] + 127) / 255;
        }
        const int tiles = tilesFor(w), edge = tiles * tiles;
        auto slice = [&](int z) { return edge * ((z / tiles) * stride + (z % tiles) * 4); };
        for (int i = 0; i < 256; ++i) {
            // Always read two valid neighbors, including at the upper endpoint.
            int scaled = i * (edge - 1), base = std::min(scaled / 255, edge - 2);
            axis[i] = {base * 4, base * stride, slice(base), slice(base + 1),
                       unsigned(scaled - base * 255)};
        }
    }

    static constexpr int edge = 17, colors = edge * edge * edge;
    bool apply(uint8_t* rgba, int count) const {
        if (!pixels || !rgba || count <= 0) return false;
        // A 256³ CLUT has a texel for every possible preview color.
        if (stride == 4 * 4096) {
            for (auto* p = rgba; p != rgba + count * 4; p += 4) {
                const int offset = (p[0] + ((p[2] & 15) << 8)) * 4 + (p[1] + ((p[2] >> 4) << 8)) * stride;
                std::memcpy(p, pixels.get() + offset, 3);
            }
            return true;
        }
        // Evaluate postlookup at the generated correction's 8-bit codes. Keep all
        // three weight products until the final round (255^4 fits uint32_t).
        for (auto* p = rgba; p != rgba + count * 4; p += 4) {
            const Axis& r = axis[p[0]], &g = axis[p[1]], &b = axis[p[2]];
            const auto* xy = pixels.get() + r.red + g.green;
            const auto* lo = xy + b.blue0;
            const auto* hi = xy + b.blue1;
            constexpr unsigned scale = 255 * 255 * 255;
#if defined(__aarch64__)
            // Two adjacent RGBA texels per load. Interpolate green first,
            // keeping both red neighbors in the low/high halves until last.
            const auto y = vdup_n_u8(g.fraction), iy = vmvn_u8(y);
            auto rows = [&](const uint8_t* v) {
                return vmlal_u8(vmull_u8(vld1_u8(v), iy), vld1_u8(v + stride), y);
            };
            const auto a = rows(lo), z = rows(hi);
            const auto left = vmlal_n_u16(vmull_n_u16(vget_low_u16(a), 255 - b.fraction),
                                          vget_low_u16(z), b.fraction);
            const auto right = vmlal_high_n_u16(vmull_high_n_u16(a, 255 - b.fraction), z, b.fraction);
            const auto value = vmlaq_n_u32(vmulq_n_u32(left, 255 - r.fraction), right, r.fraction);
            const uint32x4_t result = (value + scale / 2) / scale;
            const auto bytes = vmovn_u16(vcombine_u16(vmovn_u32(result), vdup_n_u16(0)));
            uint32_t packed = vget_lane_u32(vreinterpret_u32_u8(bytes), 0) | 0xff000000u;
            std::memcpy(p, &packed, 4);
#else
            auto mix = [](unsigned x, unsigned y, unsigned t) { return x * (255 - t) + y * t; };
            auto row = [&](const uint8_t* v) { return mix(v[0], v[4], r.fraction); };
            auto plane = [&](const uint8_t* v) { return mix(row(v), row(v + stride), g.fraction); };
            for (int c = 0; c < 3; ++c) {
                unsigned value = mix(plane(lo + c), plane(hi + c), b.fraction);
                p[c] = (value + scale / 2) / scale;
            }
#endif
        }
        return true;
    }
};
} // namespace photon::microPipeline
