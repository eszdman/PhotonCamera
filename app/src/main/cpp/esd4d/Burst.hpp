//
// Created by eszdman on 19.11.2026.
//

#pragma once
#include "framework/CaptureTimings.hpp"
#include "Bayer.hpp"
#include "framework/DenoiseSupport.hpp"
#include "Tunables.hpp"
#include <functional>
#include <filesystem>
#include <optional>

namespace photon::esd4d {
struct BurstFrame {
    std::vector<std::uint16_t> pixels;
    SampleFormat format = SampleFormat::SensorU16;
    float layerMultiplier = 1;
    int iso = 100;
    std::array<int, 2> cropOrigin{};
    bool binned = false;
    // Column-major raw-pixel homography from reference to this frame.
    std::optional<std::array<float, 9>> homography;
    // Owned until the first consumer needs a normalized Bayer plane.
    std::vector<std::uint8_t> packedRaw10;
    // Borrowed packed10 span into the caller's buffer (zero-copy collect).
    // Valid only until a consumer decodes it; the caller must keep the
    // backing buffer alive until the burst finishes (KomputeBurst does).
    const std::uint8_t* packedSpan = nullptr;
    size_t packedSpanBytes = 0;
    bool hasPacked() const { return packedSpan != nullptr || !packedRaw10.empty(); }
    const std::uint8_t* packedData() const { return packedSpan != nullptr ? packedSpan : packedRaw10.data(); }
    size_t packedSize() const { return packedSpan != nullptr ? packedSpanBytes : packedRaw10.size(); }
    std::int64_t exposureNs = 0; // Actual shutter time, not the relative merge weight.
    float exposure() const { return 1.f / layerMultiplier; }
    std::vector<std::uint16_t> unpackRaw10(const Sensor& sensor) const {
        return unpackNormalizedRaw10(sensor,
                packedSpan != nullptr ? packedSpan : packedRaw10.data(),
                packedSpan != nullptr ? packedSpanBytes : packedRaw10.size());
    }
    void useDecodedRaw10(std::vector<std::uint16_t> decoded) {
        pixels = std::move(decoded);
        packedSpan = nullptr;
        packedSpanBytes = 0;
        format = SampleFormat::NormalizedF16;
        std::vector<std::uint8_t>().swap(packedRaw10);
    }
    void decodeRaw10(const Sensor& sensor) {
        if (packedSpan) {
            pixels = unpackNormalizedRaw10(sensor, packedSpan, packedSpanBytes);
            packedSpan = nullptr;
            packedSpanBytes = 0;
        } else {
            pixels = unpackNormalizedRaw10(sensor, packedRaw10.data(), packedRaw10.size());
        }
        format = SampleFormat::NormalizedF16;
        std::vector<std::uint8_t>().swap(packedRaw10);
    }
};
struct NoiseModel {
    double s = 0, o = 0;
};
struct NoiseCalibration {
    // The caller owns storage and binds the camera/ISO key for this burst.
    std::optional<NoiseModel> prior;
    std::function<std::optional<NoiseModel>(NoiseModel, float confidence)> commit;
    bool allowLowCoverage = false; // Render-only inference when all grids lack brightness range.
};
using MotionProvider = std::function<Warp(std::size_t, const BurstFrame&, const BurstFrame&)>;
struct HotPixelStats {
    std::size_t candidates = 0;
    std::size_t verifiedCandidates = 0;
    bool rejectedOverfull = false; // Confirmed defects exceeded the sensor safety limit.
    std::vector<int> correctedPerFrame;
};
struct BurstOptions {
    Sensor sensor{};
    Esd4dTunables tunables;
    NoiseModel sensorNoise{};
    NoiseCalibration calibration;
    float mergeStrength = 0;
    bool binned = false;
    // Optional external matcher (gyro, dense flow, or an existing atlas).
    // The callback receives normalized half-float Bayer pixels.
    MotionProvider motion;
    // Optional synchronous replay probes. The field may be replaced before warp.
    std::function<void(size_t, Warp&)> inspectMotion;
    std::function<void(size_t, float, float, float, const uint32_t*, const uint32_t*, const uint32_t*)> inspectMerge;
    HotPixelStats* hotPixelStats = nullptr;
    // Caller scopes this directory to the physical camera and source resolution.
    // Empty for anonymous captures; never mix their history with a real sensor.
    std::filesystem::path hotPixelDirectory;
    float alignmentNoiseScale = 1;
    std::filesystem::path pipelineCacheDirectory;
    CaptureTimings* timings = nullptr;
    CaptureTimings* mergeGpuTimings = nullptr;
    CaptureTimings* alignmentWorkerTimings = nullptr;
};
bool usesHalideAlignment(const BurstOptions&, std::size_t frameCount);

struct BurstResult {
    std::vector<std::uint16_t> normalizedBayer;
    PackedQuads kernelMap;
    std::shared_ptr<DenoiseSupport> denoiseSupport;
    Geometry geometry;
    std::vector<std::size_t> hotPixelSites;
    NoiseModel appliedNoise;
    std::optional<NoiseModel> measuredNoise;
    float noiseConfidence = 0;
    float kernelSigma = 0; // Noise standard deviation supplied to the reference-frame KernelNet.
};
BurstResult processBurst(const BurstOptions&, std::vector<BurstFrame> frames);
BurstResult processBurst(const BurstOptions&, std::vector<BurstFrame> frames,
                         std::shared_ptr<gpu::ComputeContext> context);
} // namespace photon::esd4d
