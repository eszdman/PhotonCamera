#pragma once

#include <algorithm>
#include <cmath>

namespace photon::post::classic {
inline constexpr int anchors = 24, samples = 512;

// Same table for GPU texture sampling and CPU coarse / narrow-midtone lookups.
inline void fill(float* values, float sigma, float detail, float shadows, float highlights) {
    for (int k = 0; k < anchors; ++k) {
        float anchor = (k + .5f) / anchors;
        for (int i = 0; i < samples; ++i) {
            float c = float(i) / (samples - 1) - anchor;
            float slope = c > 0 ? shadows : highlights;
            float d = std::abs(c), w = std::min(d / (2 * sigma), 1.f);
            float v = d > 2 * sigma ? sigma + slope * (d - sigma)
                                    : sigma * 2 * (1 - w) * w + w * w * (sigma + sigma * slope);
            v = anchor + (c > 0 ? v : -v) + detail * c * std::exp(-c * c / (2 * sigma * sigma / 3));
            values[k * samples + i] = v;
        }
    }
}
} // namespace photon::post::classic
