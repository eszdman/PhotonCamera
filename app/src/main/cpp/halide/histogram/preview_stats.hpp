#pragma once

#include "photon_histogram.hpp"
#include "raw_preview.hpp"

namespace photon::preview {
inline constexpr int histogramWords = 3 * 256;
inline constexpr int tileCount = (width / 8) * (height / 8);
static_assert(width % 8 == 0 && height % 8 == 0);

// Tightly packed RGBA8, already in sensor order. Round only once per 8x8
// tile; the largest possible channel sum is 64 * 255, even for the SIMD path.
inline void rgbTileMeans(const uint8_t* pixels, uint32_t* tiles) {
    for (int y = 0; y < height; y += 8) {
        for (int x = 0; x < width; x += 8) {
            const auto* tile = pixels + 4 * (y * width + x);
#if defined(__aarch64__)
            uint16x4_t rs = vdup_n_u16(0), gs = vdup_n_u16(0), bs = vdup_n_u16(0);
            for (int j = 0; j < 8; ++j) {
                const auto row = vld4_u8(tile + j * width * 4);
                rs = vpadal_u8(rs, row.val[0]);
                gs = vpadal_u8(gs, row.val[1]);
                bs = vpadal_u8(bs, row.val[2]);
            }
            const unsigned r = vaddv_u16(rs), g = vaddv_u16(gs), b = vaddv_u16(bs);
#else
            unsigned r = 0, g = 0, b = 0;
            for (int j = 0; j < 8; ++j) {
                const auto* row = tile + j * width * 4;
                for (int i = 0; i < 8; ++i) {
                    r += row[4 * i];
                    g += row[4 * i + 1];
                    b += row[4 * i + 2];
                }
            }
#endif
            *tiles++ = (r + 32) / 64 | ((g + 32) / 64 << 8) | ((b + 32) / 64 << 16);
        }
    }
}

// DspHistogram.count: optional 0x00BBGGRR tiles follow the unchanged counts.
inline bool rgba8Stats(const uint8_t* pixels, uint32_t* out, int words) {
    if (words != histogramWords && words != histogramWords + tileCount) return false;
    if (histogram::rgba8Dense(pixels, width, height, width * 4, 256, out)) return false;
    if (words > histogramWords) rgbTileMeans(pixels, out + histogramWords);
    return true;
}
} // namespace photon::preview
