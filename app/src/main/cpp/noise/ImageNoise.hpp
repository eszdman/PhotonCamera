#pragma once
#include "NoiseNetwork.hpp"
#include <algorithm>
#include <array>
#include <cmath>
#include <limits>
#include <stdexcept>

// Image-only, four-grid checkpoint exported by
// NoiseEstimator/train_confidence.py.
namespace noise {
struct Result {
    float shot, offset;
    bool usable;
    float confidence = 0;
    bool eligibleForMemory = false;
    bool lowCoverage = false;
};

struct SmoothBin {
    std::array<float, 144> variance;
    int count = 0;
    float brightness = 0;
};

inline constexpr float maxReadCorrection = .4f;

inline bool shadowCoverage(const std::array<float, 57>& input) {
    float low = std::numeric_limits<float>::infinity(), high = -low;
    // Require two stops between the mean brightnesses of reliable shadow bins.
    for (int i = 28; i < 44; i += 4) {
        if (input[i] < std::log1p(8.f) || input[i + 3] - input[i + 2] >= std::log(2.f))
            continue;
        if (i < 36)
            low = std::min(low, input[i + 1]);
        else
            high = std::max(high, input[i + 1]);
    }
    return high - low >= std::log(4.f);
}

inline float refineReadOffset(const std::array<float, 57>& input, float shot, float offset) {
    struct Evidence {
        float intercept, weight;
    };
    std::array<Evidence, 7> bins{};
    int n = 0;
    float total = 0, readTiles = 0;
    bool hasShadow = false;
    for (int i = 28; i < 56; i += 4) {
        const float count = std::round(std::expm1(input[i]));
        const float b = std::exp(input[i + 1]);
        if (count < 3 || b >= .20f || input[i + 3] - input[i + 2] >= std::log(2.f))
            continue;
        const float signalVariance = shot * b;
        const float fraction = offset / (offset + signalVariance);
        const float weight = std::min(count, 20.f) * fraction * fraction;
        bins[n++] = {std::exp(input[i + 2]) / .79f - signalVariance, weight};
        total += weight;
        if (signalVariance < offset)
            readTiles += count;
        hasShadow |= b < .08f;
    }
    if (n < 2 || !hasShadow)
        return offset;
    std::stable_sort(bins.begin(), bins.begin() + n,
                     [](auto a, auto b) { return a.intercept < b.intercept; });
    float cumulative = 0;
    for (int i = 0; i < n; ++i) {
        cumulative += bins[i].weight;
        if (cumulative >= total * .5f) {
            const float strength = maxReadCorrection * std::min(total / .25f, 1.f) / (1.f + readTiles / 4.f);
            return offset * std::pow(std::clamp(bins[i].intercept / offset, 1.f, 3.f), strength);
        }
    }
    return offset;
}

template <class Luma>
Result estimateView(int width, int height, const Luma& readLuma, int phaseY, int phaseX,
                    std::array<float, 3>& evidence, bool allowLowCoverage) {
    if (width < 8 || height < 8)
        throw std::invalid_argument("Invalid guide geometry");
    constexpr std::array<float, 8> smoothEdges{0, .004f, .012f, .032f, .08f, .2f, .5f, .9f};
    constexpr std::array<float, 8> edges{.001f, .008f, .025f, .06f, .14f, .32f, .64f, .90f};
    std::array<std::array<float, 144>, 7> bins;
    std::array<int, 7> counts{};
    std::array<SmoothBin, 7> smoothRows;
    for (int gy = 0; gy < 12; ++gy) {
        int top = std::min((6 * gy + 3 + phaseY) * height / 72, height - 8);
        for (int gx = 0; gx < 12; ++gx) {
            int left = std::min((6 * gx + 3 + phaseX) * width / 72, width - 8);
            float quadrants[4]{};
            float tile[8][8], brightness = 0, variance = 0;
            for (int y = 0; y < 8; ++y)
                for (int x = 0; x < 8; ++x) {
                    float luma = readLuma(left + x, top + y);
                    if (!std::isfinite(luma))
                        throw std::invalid_argument("Non-finite KernelNet luma");
                    tile[y][x] = luma * luma;
                    brightness += tile[y][x];
                    quadrants[(y / 4) * 2 + x / 4] += tile[y][x];
                    if (y && x) {
                        float delta = tile[y][x] - tile[y - 1][x] - tile[y][x - 1] + tile[y - 1][x - 1];
                        variance += delta * delta;
                    }
                }
            brightness /= 64;
            variance /= 49;
            float structure = 0;
            for (float sum : quadrants) {
                const float d = sum / 16 - brightness;
                structure += d * d;
            }
            if (brightness >= 0 && brightness < smoothEdges.back() && variance > 0 &&
                structure * .25f < .20f * std::max(variance, 1e-12f)) {
                auto& row = smoothRows[std::upper_bound(smoothEdges.begin(), smoothEdges.end(), brightness) -
                                       smoothEdges.begin() - 1];
                row.brightness += brightness;
                row.variance[row.count++] = std::log(variance);
            }
            if (brightness < edges.front() || brightness >= edges.back())
                continue;
            size_t bin = std::upper_bound(edges.begin(), edges.end(), brightness) - edges.begin() - 1;
            bins[bin][counts[bin]++] = std::log(std::max(variance, 1e-12f));
        }
    }
    std::array<float, 57> input{};
    auto quantile = [](const auto& values, int count, float fraction) {
        float rank = (count - 1) * fraction;
        int left = int(rank), right = std::min(left + 1, count - 1);
        return values[left] + (rank - left) * (values[right] - values[left]);
    };
    for (size_t i = 0; i < bins.size(); ++i) {
        const int n = counts[i];
        if (n) {
            input[4 * i] = std::log1p(n);
            std::sort(bins[i].begin(), bins[i].begin() + n);
            input[4 * i + 1] = quantile(bins[i], n, .15f);
            input[4 * i + 2] = quantile(bins[i], n, .5f);
            input[4 * i + 3] = quantile(bins[i], n, .85f);
        }
        auto& row = smoothRows[i];
        if (row.count) {
            const int j = 28 + 4 * i;
            input[j] = std::log1p(row.count);
            input[j + 1] = std::log(std::max(1e-8f, row.brightness / row.count));
            std::sort(row.variance.begin(), row.variance.begin() + row.count);
            input[j + 2] = quantile(row.variance, row.count, .25f);
            input[j + 3] = quantile(row.variance, row.count, .5f);
        }
    }
    const bool broadCoverage = *std::max_element(counts.begin(), counts.begin() + 3) >= 4 &&
                               *std::max_element(counts.begin() + 3, counts.end()) >= 4;
    const bool lowCoverage = !broadCoverage && !shadowCoverage(input);
    // A dark image can still carry measured tile variances. An entirely empty
    // feature vector (e.g. a zero-filled buffer) has nothing to estimate from.
    if (lowCoverage && (!allowLowCoverage || input == std::array<float, 57>{}))
        return {networkConfig().darkPair[0], networkConfig().darkPair[1], false};
    // Feature 56 was held at zero during image-only training.
    const auto out = predictLogPair(input);
    const float shot = std::exp(out[0]);
    const float offset = refineReadOffset(input, shot, std::exp(out[1]));
    if (lowCoverage)
        return {shot, offset, true, 0, false, true};
    float read = 0, lit = 0, mismatch = 0, total = 0;
    for (int i = 28; i < 56; i += 4) {
        const float n = std::round(std::expm1(input[i]));
        if (n < 3 || input[i + 3] - input[i + 2] >= std::log(2.f))
            continue;
        const float variance = shot * std::exp(input[i + 1]) + offset;
        const float fraction = offset / variance;
        const float weight = std::min(n, 20.f);
        read += weight * fraction * fraction;
        lit += weight * (1 - fraction) * (1 - fraction);
        mismatch += weight * std::abs(input[i + 2] - std::log(.79f * variance));
        total += weight;
    }
    evidence = {std::log1p(read), std::log1p(lit), mismatch / std::max(1.f, total)};
    return {shot, offset, true};
}

template <class Luma> Result estimate(int width, int height, const Luma& readLuma, bool allowLowCoverage = false) {
    std::array<float, 3> gridEvidence{};
    constexpr int phases[][2] = {{0, 0}, {-2, -2}, {-2, 2}, {2, 0}};
    std::array<float, 7> evidence{};
    std::array<float, 4> shots{}, offsets{};
    Result last{};
    int n = 0, weak = 0;
    float meanShot = 0, meanOffset = 0, weakShot = 0, weakOffset = 0;
    for (auto& phase : phases) {
        last = estimateView(width, height, readLuma, phase[0], phase[1], gridEvidence, allowLowCoverage && !n);
        if (!last.usable)
            continue;
        // Never dilute a covered grid or use the quality head outside its training domain.
        if (last.lowCoverage) {
            weakShot += std::log(last.shot);
            weakOffset += std::log(last.offset);
            ++weak;
            continue;
        }
        shots[n] = std::log(last.shot);
        offsets[n] = std::log(last.offset);
        meanShot += shots[n];
        meanOffset += offsets[n];
        for (int i = 0; i < 3; ++i)
            evidence[i + 1] += gridEvidence[i];
        ++n;
    }
    if (!n && weak)
        return {std::exp(weakShot / weak), std::exp(weakOffset / weak), true, 0, false, true};
    if (!n)
        return last;
    meanShot /= n;
    meanOffset /= n;
    Result result{std::exp(meanShot), std::exp(meanOffset), true};
    if (n < 2)
        return result;
    evidence[0] = n / 4.f;
    for (int i = 1; i <= 3; ++i)
        evidence[i] /= n;
    for (int i = 0; i < n; ++i) {
        evidence[4] += (shots[i] - meanShot) * (shots[i] - meanShot);
        evidence[5] += (offsets[i] - meanOffset) * (offsets[i] - meanOffset);
    }
    evidence[4] = std::sqrt(evidence[4] / n);
    evidence[5] = std::sqrt(evidence[5] / n);
    evidence[6] = meanOffset - meanShot;
    const float score = predictQualityLogit(evidence);
    result.confidence = 1.f / (1.f + std::exp(-std::clamp(score, -50.f, 50.f)));
    result.eligibleForMemory = result.confidence >= networkConfig().memoryThreshold;
    return result;
}

// KernelNet may pad each row to four floats and scale RAW by reference
// exposure. Undo that scale on the sampled square-root values to recover the
// training domain.
inline Result predictGuide(const float* guide, int width, int height, int stride, float layerMultiplier,
                           bool allowLowCoverage = false) {
    if (!guide || width < 8 || height < 8 || stride < width || !std::isfinite(layerMultiplier) ||
        layerMultiplier <= 0)
        return {networkConfig().darkPair[0], networkConfig().darkPair[1], false};
    const float scale = std::sqrt(layerMultiplier);
    return estimate(width, height, [&](int x, int y) { return guide[size_t(y) * stride + x] * scale; }, allowLowCoverage);
}
} // namespace noise
