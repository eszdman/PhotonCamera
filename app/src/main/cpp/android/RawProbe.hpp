#pragma once

#include "../packedRaw.hpp"
#include <algorithm>
#include <array>
#include <cstdint>
#include <string>

namespace photon {
namespace rawprobe {
// Two snapshots of the same 16 sites. No global state or pointers to camera memory.
constexpr int sites = 16;
using Snapshots = std::array<int16_t, 2 * sites>;

inline bool supported(int bits, int width, int height) {
    return (bits == 10 || bits == 12 || bits == 14) && width >= 4 && width % 4 == 0 && height >= 2;
}

// A four-pixel group in each quadrant, alternating Bayer row parity. Callers
// validate the full active rectangle, including its last row, before sampling.
template<class Visit>
inline void visit(int width, int height, Visit pixel) {
    for (int i = 0; i < 4; ++i) {
        const int x = 4 * ((1 + 2 * (i & 1)) * (width / 4) / 4);
        const int y = 2 * ((1 + (i & 2)) * (height / 2) / 4) + (i & 1);
        for (int lane = 0; lane < 4; ++lane) pixel(i * 4 + lane, x + lane, y);
    }
}

inline void sample(const uint8_t* data, int width, int height, int stride, int bits, int16_t* out) {
    visit(width, height, [&](int i, int x, int y) {
        out[i] = packedSensorSample(data + size_t(y) * stride, x, bits);
    });
}

struct Burst {
    int frames = 0, zeroSource = 0, copyMismatch = 0, changedBeforeMerge = 0;
    std::array<int16_t, sites> anchor{};

    void add(const Snapshots& snapshots, const uint8_t* data, int width, int height, int bits) {
        const auto* source = snapshots.data();
        const auto* copy = source + sites;
        if (frames == 0) std::copy_n(source, sites, anchor.begin());
        ++frames;
        std::array<int16_t, sites> current;
        sample(data, width, height, width / 4 * (bits / 2), bits, current.data());
        zeroSource += *std::max_element(source, source + sites) == 0;
        copyMismatch += !std::equal(source, source + sites, copy);
        changedBeforeMerge += !std::equal(current.begin(), current.end(), copy);
    }

    std::string summary(const uint16_t* merged, int width, int height, int bits) const {
        int positive = 0, nonFinite = 0;
        visit(width, height, [&](int, int x, int y) {
            const uint16_t half = merged[size_t(y) * width + x];
            if ((half & 0x7c00) == 0x7c00) ++nonFinite;
            else if (half && half < 0x8000) ++positive;
        });
        std::string out = "RAW" + std::to_string(bits) + " source=[";
        for (int i = 0; i < sites; ++i) {
            if (i) out += ',';
            out += std::to_string(anchor[i]);
        }
        return out + "] frames=" + std::to_string(frames) + " zeroSource=" + std::to_string(zeroSource)
                + " copyMismatch=" + std::to_string(copyMismatch)
                + " changedBeforeMerge=" + std::to_string(changedBeforeMerge)
                + " mergedPositive=" + std::to_string(positive) + "/16 nonFinite=" + std::to_string(nonFinite);
    }
};
} // namespace rawprobe
} // namespace photon
