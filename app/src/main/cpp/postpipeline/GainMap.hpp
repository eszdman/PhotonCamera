#pragma once

#include <cstdint>
#include <numeric>

namespace photon::post {

/** Median of a 256-bin base histogram, used to anchor the gain map. */
inline float gainMapMedian(const uint32_t* bins) {
    auto total = std::accumulate(bins, bins + 256, uint64_t(0));
    if (!total) return 0;
    auto left = total / 2;
    for (int i = 255; i >= 0; --i) {
        if (left < bins[i]) return float((i + 1 - double(left) / bins[i]) / 255.);
        left -= bins[i];
    }
    return 1;
}

} // namespace photon::post
