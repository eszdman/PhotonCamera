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
    // Tight Android RAW10/12/14 or LSB-first at other depths, owned or borrowed until decode.
    unsigned packedBits = 0;
    std::vector<std::uint8_t> packedRaw;
    // Valid only until a consumer decodes it; the caller must keep the
    // backing buffer alive until the burst finishes (KomputeBurst does).
    const std::uint8_t* packedSpan = nullptr;
    size_t packedSpanBytes = 0;
    bool hasPacked() const { return packedBits != 0 || packedSpan != nullptr || !packedRaw.empty(); }
    const std::uint8_t* packedData() const { return packedSpan != nullptr ? packedSpan : packedRaw.data(); }
    size_t packedSize() const { return packedSpan != nullptr ? packedSpanBytes : packedRaw.size(); }
    std::int64_t exposureNs = 0; // Actual shutter time, not the relative merge weight.
    std::size_t sourceIndex = 0; // File order, independent of the reference and merge order.
    float exposure() const { return 1.f / layerMultiplier; }
    std::vector<std::uint16_t> unpackRaw(const Sensor& sensor, std::vector<std::uint16_t> output = {},
                                         bool parallelRows = true) const {
        return unpackNormalizedRaw(sensor, packedData(), packedSize(), packedBits, std::move(output), parallelRows);
    }
    void useDecodedRaw(std::vector<std::uint16_t> decoded) {
        pixels = std::move(decoded);
        packedBits = 0;
        packedSpan = nullptr;
        packedSpanBytes = 0;
        format = SampleFormat::NormalizedF16;
        std::vector<std::uint8_t>().swap(packedRaw);
    }
    void decodeRaw(const Sensor& sensor, bool parallelRows = true) {
        useDecodedRaw(unpackRaw(sensor, std::move(pixels), parallelRows));
    }
};
// File-backed frames carry metadata only. One reader at a time writes into a
// caller-owned plane, including any corrections in the source sample domain.
// The caller keeps the loader alive for the synchronous processBurst call.
struct FrameLoader {
    virtual ~FrameLoader() = default;
    virtual void load(std::size_t sourceIndex, std::vector<std::uint16_t>& destination) = 0;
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
    FrameLoader* loader = nullptr;
    // Called on the processBurst thread, never the decode/alignment workers.
    std::function<void(std::size_t, std::size_t)> progress;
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
    std::size_t frameCacheHits = 0; // Detector planes reused without a second decode.
    float kernelSigma = 0; // Noise standard deviation supplied to the reference-frame KernelNet.
};
BurstResult processBurst(const BurstOptions&, std::vector<BurstFrame> frames);
BurstResult processBurst(const BurstOptions&, std::vector<BurstFrame> frames,
                         std::shared_ptr<gpu::ComputeContext> context);
} // namespace photon::esd4d
