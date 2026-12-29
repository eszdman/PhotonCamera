#pragma once

#include <algorithm>
#include <array>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <limits>
#include <numeric>
#include <vector>

// CPU-only part of the post pipeline. The sparse preview supplies its own
// histogram and consumes the same 1024 samples without a GPU round trip.
namespace photon::post::exposure {
inline float mix(float a, float b, float w) { return a * (1 - w) + b * w; }
inline float encode(float x) { return x <= .0031308f ? x * 12.92f : 1.055f * std::pow(x, 1.f / 2.4f) - .055f; }
inline float reinhard(float v, float white) { return v * (1.f + v / (white * white)) / (1.f + v); }

struct ExposureEstimate {
    float gain, white;
};

template<class Settings>
ExposureEstimate estimate(const std::vector<uint32_t>& hist, const std::vector<float>& mapped,
                          const Settings& t, double variance) {
    const int n = t.histSize;
    const uint64_t total = std::accumulate(hist.begin(), hist.end(), uint64_t(0));
    float sum = 0;
    uint64_t count = 0;
    for (int i = 0; i < n - 1 && count <= total * t.fillCoefficient; ++i) {
        float weighted = 0;
        for (int c = 0; c < 3; ++c) {
            weighted += hist[c * n + i] * std::min(mapped[c * n + i], float(n - 1));
            count += hist[c * n + i];
        }
        sum += weighted;
    }
    const float target = (n / 256.f) * t.target;
    const float avg = count ? sum / count : target;
    const float gain = std::min(
        {target / std::max(avg, 1e-4f), t.gainMax, std::max(1.f, float(t.noiseMax / std::sqrt(variance)))});
    float white = std::numeric_limits<float>::max();
    for (int c = 0; c < 3; ++c) {
        uint64_t mass = std::accumulate(hist.begin() + c * n, hist.begin() + (c + 1) * n, uint64_t(0));
        count = 0;
        sum = 0;
        for (int i = n - 1; i > std::max(n * 2. / 3., n / (gain + .001)); --i) {
            sum += hist[c * n + i] * mapped[c * n + i];
            count += hist[c * n + i];
            if (count > mass * .005f) break;
        }
        white = std::min(white, (count ? sum / count : n - 1.f) / n);
    }
    return {gain, white};
}

inline std::array<float, 3> channelExtent(const std::array<float, 3>& whitePoint) {
    std::array<float, 3> extent{};
    for (int c = 0; c < 3; ++c) {
        float wp = whitePoint[c];
        extent[c] = wp > 0 && wp < 1 ? 1 / wp : 1;
    }
    extent[1] = std::max(extent[1],
                         float(std::pow((std::cbrt(double(extent[0])) + std::cbrt(double(extent[2]))) * .5, 3)));
    return extent;
}

// The AE white search only visits bins above n/gain. In a bright scene
// (gain <= 1) it can skip the entire histogram even when recovered green
// contains texture above 1. Keep the AE midtones, but give that texture its
// own LUT coordinates instead of sampling the last texel for all of it.
struct RecoveredRange {
    float scale = 1.f, amount = 0.f;

    float compress(float x, float pivot) const {
        if (scale <= 1.f) return x;
        // Join the original slope to a linear highlight segment with a
        // quadratic transition. Both slopes stay positive; scale maps to 1.
        constexpr float radius = .18f;
        pivot = std::clamp(pivot, radius, 1.f - radius);
        float d = x - pivot;
        float t = std::clamp(d + radius, 0.f, 2 * radius);
        float excess = t * t / (4 * radius) + std::max(d - radius, 0.f);
        return x - excess * ((scale - 1.f) / (scale - pivot));
    }
};

inline RecoveredRange recoveredRange(const uint32_t* green, int n, float extent, float white) {
    if (extent <= white) return {};
    const uint64_t total = std::accumulate(green, green + n, uint64_t(0));
    if (!total) return {};
    // Robust peak: average the top 0.1%, not one hot pixel. Fade in with
    // area so a small specular reflection cannot re-expose the image.
    const uint64_t tail = std::max<uint64_t>(1, total / 1000);
    uint64_t count = 0;
    double peakSum = 0;
    for (int i = n - 1; i > 0; --i) {
        float value = float(i) / (n - 1) * extent;
        if (value <= white * 1.03f) break;
        if (count < tail) peakSum += value * std::min<uint64_t>(tail - count, green[i]);
        count += green[i];
    }
    float amount = std::clamp((float(count) / total - .001f) / .014f, 0.f, 1.f);
    if (amount <= 0.f) return {};
    amount *= amount * (3 - 2 * amount);
    // Leave room above the average tail for brighter peaks and the CCM.
    float ceiling = std::min(extent, 1.10f * float(peakSum / tail));
    return {mix(1.f, ceiling / white, amount), amount};
}

// The caller supplies 3 * histSize entries in each buffer. Never grow scratch here.
template<class Settings, class Store>
void build(const Settings& t, const std::vector<uint32_t>& hist, const std::array<float, 3>& extent,
           double variance, float& adaptiveWhitePoint, std::vector<float>& mapped, Store store,
           bool recoveredBayer = false) {
    const int n = t.histSize;
    assert(hist.size() == size_t(3 * n) && mapped.size() == hist.size());
    auto measure = [&] {
        for (int c = 0; c < 3; ++c)
            for (int i = 0; i < n; ++i)
                mapped[c * n + i] = encode((i + .5f) / (n - 1) * extent[c] / adaptiveWhitePoint) * (n - 1);
        return estimate(hist, mapped, t, variance);
    };
    auto scene = measure();
    if (t.adaptiveWhitePointEnable && t.enableWP && scene.white > 1) {
        adaptiveWhitePoint = std::pow((scene.white + .055f) / 1.055f, 2.4f);
        scene = measure();
    }
    float gain = scene.gain, left = 0, right = 0;
    for (int i = 0; i < n; ++i) {
        float v = float(i) / (n - 1) * gain;
        left += std::min(v, 1.f);
        right += reinhard(v, gain);
    }
    gain *= left / right;
    float white = t.enableWP ? mix(gain, scene.white * gain, t.whiteApply) : gain;
    auto response = [&](float x) { return reinhard(mix(x, std::sqrt(x), t.applyGammaMix) * gain, white); };
    float knee = 1;
    if (t.highlightCompression) {
        uint64_t clipped = 0, total = 0;
        for (size_t i = 0; i < hist.size(); ++i) {
            total += hist[i];
            if (response(mapped[i] / (n - 1)) > 1 + t.clipTolerance) clipped += hist[i];
        }
        float frac = total ? float(clipped) / total : 0;
        knee = mix(t.kneeMax, std::min(t.kneeMin, t.kneeMax), std::min(frac / std::max(t.kneeRef, .0001f), 1.f));
    }
    RecoveredRange range;
    if (recoveredBayer && t.highlightCompression && t.enableWP && t.adaptiveWhitePointEnable) {
        range = recoveredRange(hist.data() + n, n, extent[1], adaptiveWhitePoint);
        adaptiveWhitePoint *= range.scale;
    }
    constexpr int length = 1024;
    for (int i = 0; i < length; ++i) {
        float x = float(i) / float(length - 1) * range.scale;
        float v = response(range.compress(x, t.kneeMin));
        v = mix(v, v * v, t.applyGammaMix);
        if (v > knee && knee < 1) {
            float g = (v - knee) / (1 - knee);
            // Do not flatten the recovered segment a second time.
            v = mix(knee + (1 - knee) * g * g, v, range.amount);
        }
        store(i, std::clamp(v, 0.f, 1.f));
    }
}
} // namespace photon::post::exposure
