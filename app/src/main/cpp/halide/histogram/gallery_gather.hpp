#pragma once
#include "photon_histogram.hpp"
#include <cstring>
#include <memory>
#include <new>

namespace photon::histogram::detail {
// Source dimensions and pitch must already be validated. A bitmap need not be
// word-aligned, and padding at the end of a row need not be a multiple of four.
struct GallerySamples {
    int width, height;
    std::unique_ptr<uint8_t[]> pixels;

    GallerySamples(const void* source, int w, int h, int rowBytes)
        : width(gatherExtent(w)), height(gatherExtent(h)),
          pixels(new (std::nothrow) uint8_t[4 * width * height]) {
        if (!pixels) return;
        auto* dst = pixels.get();
        for (int y = 0; y < height; ++y) {
            const auto* row = static_cast<const uint8_t*>(source) + gatherStep * y * rowBytes;
            for (int x = 0; x < width; ++x, dst += 4) std::memcpy(dst, row + 4 * gatherStep * x, 4);
        }
    }
};
} // namespace photon::histogram::detail
