//
// Created by eszdman on 21.11.2026.
//

#pragma once
#include "PostNodeSettings.hpp"
#include "framework/CaptureTimings.hpp"
#include "framework/kompute/ComputeContext.hpp"
#include "framework/DenoiseSupport.hpp"
#include "framework/tuning/Preferences.hpp"
#include <array>
#include <cstdint>
#include <vector>
#include <functional>
#include <memory>

namespace photon::esd4d { struct BurstResult; }

namespace photon::post {
struct Size {
    std::int32_t x, y;
};
enum class Demosaicing { amaze, legacy, quad, monochrome, mergedRgb, tca3fast, tca4pyr };
// Both TCA methods share the AMaZE tile and denoising contract.
inline constexpr bool usesBayerTiles(Demosaicing method) {
    return method == Demosaicing::amaze || method == Demosaicing::tca3fast || method == Demosaicing::tca4pyr;
}

struct LinearParameters {
    settings::ABLC blackLevels;
    int tileSize = 1024;
    float noiseS = 0, noiseO = 0, quadGradSize = 1.5f;
    std::array<float, 3> whitePoint{1, 1, 1};
    std::array<float, 4> monoBlackLevel{};
    bool denoise = false;
    ESD3D2 esd3d;
    float noiseMultiplier = 1.f; // 2^NR slider, in variance units.

    // The merged coefficients already include the slider. Per-quad filters
    // instead start from the unmodified single-frame estimate and divide by
    // measured support in the shader. Apply strength only to their local copy.
    std::array<float, 2> denoiseVariance(const DenoiseSupport* support) const {
        if (!support) return {noiseS, noiseO};
        const auto& model = support->singleFrameNoise;
        return {model[0] * noiseMultiplier, model[1] * noiseMultiplier};
    }

    std::array<float, 3> sensorGains() const;
};
struct LinearSettings : LinearParameters {
    Demosaicing demosaicing = Demosaicing::tca3fast;
};

struct RgbaImage {
    Size size;
    std::vector<std::uint32_t> pixels;
};
// One packed little-endian RGBA8 word per pixel, as in the Android bitmap sink.
struct SdrImage {
    Size size;
    std::vector<std::uint32_t> pixels;
};

struct DisplaySettings {
    settings::LocalLaplacian2 localContrast;
    settings::Sharpen2 sharpen;
    bool captureSharpening = false, mirror = false;
    float sharpness = 0, captureRadius = 1, captureIntensity = 0;
    std::array<float, 8> aberration{};
    int rotationDegrees = 0;
    RgbaImage watermark{};
};
// Starts after tone mapping and crop expansion, returns the oriented SDR image.
SdrImage finishDisplay(gpu::ComputeContext&, const RgbaImage&, const DisplaySettings&, float noiseS = 0,
                       float noiseO = 0, const settings::PostPipeline& graph = {});

struct BayerSettings : settings::Bayer2Float {
    int cfaPattern = 0;
    Size offset{};
    Size mapSize{1, 1};
    // Row-major RGBA16F lens shading grid, two words per texel (R,G1,G2,B).
    std::vector<std::uint32_t> gainMap{0x3c003c00, 0x3c003c00};
};

struct ToneSettings {
    settings::AutoExposureCurve exposure;
    settings::Initial initial;
    settings::ModernInitial modern;
    // Render and tag the display signal in Display P3 instead of sRGB.
    bool displayP3 = false;
    // Row-major camera color transforms.
    std::array<float, 9> sensorToIntermediate{1, 0, 0, 0, 1, 0, 0, 0, 1};
    std::array<float, 9> intermediateToSRGB{1, 0, 0, 0, 1, 0, 0, 0, 1};
    Size hsvSize{};
    std::vector<float> hsvMap; // DCP hue/saturation adjustments, interleaved RGB32F.
    SdrImage postLut{};        // Decoded square, tiled lookup bitmap.
    Size sensorPixels{};
    float saturation = 1, contrast = 0, shadows = 0;
};
struct PostPipelineSettings {
    CaptureTimings* timings = nullptr;
    CaptureTimings* gpuTimings = nullptr;
    settings::PostPipeline graph;
    BayerSettings bayer;
    LinearParameters linear;
    int sensorMode = 0;
    bool mergedRgb = false;
    LinearSettings linearSettings() const;
    ToneSettings tone;
    settings::DeconvolutionSharpening sharpening;
    DisplaySettings display;
    // Request a packed RGBA1010102 display sink instead of RGBA8.
    bool tenBitOutput = false;
    // Set wideAspect only when the capture controller has not already zoom-cropped the sensor.
    bool wideAspect = false;
    using Preferences = tuning::Preferences;
    void loadTunables(const Preferences&);
    Size fullRawSize{};    // Set on a digitally cropped capture.
    // Transfer the reference map and its generation sigma from a completed native burst.
    std::shared_ptr<const DenoiseSupport> denoiseSupport;
    void takeKernelMap(esd4d::BurstResult&);
    RgbaImage kernelMap{}; // ESD4D's packed FP16 (s1, s2, rho, 1) map, if available.
    float kernelSigma = 0; // Generator input sigma. Zero means the map already matches the post noise.
    KernelDenoiseV3 kernelDenoise;
    settings::KernelNetPrep kernelNet;
    settings::UpscaleCrop upscale;
};
// Supply normalized binary16 samples. mergedRgb takes interleaved R,G,B triples.
SdrImage renderPostPipeline(gpu::ComputeContext&, Size image, const std::vector<uint16_t>& merged,
                            const PostPipelineSettings&, SdrImage* ultraHdrGainMap = nullptr,
                            float gainMapScale = 6.f);

// Keeps the mapped RGBA8 readback alive after the render graph is destroyed.
// The owning compute context must outlive this view.
struct SdrReadback {
    Size size;
    std::shared_ptr<const uint32_t> pixels;
    bool tenBit = false;
};
SdrReadback renderPostReadback(gpu::ComputeContext&, Size image, const uint16_t* merged,
                               std::size_t sampleCount, const PostPipelineSettings&, SdrImage* ultraHdrGainMap,
                               float gainMapScale);

// Borrows the input until return. The RGBA8 output is valid during the synchronous callback.
void renderPostPipelineTo(gpu::ComputeContext&, Size image, const uint16_t* merged, std::size_t sampleCount,
                          const PostPipelineSettings&, SdrImage* ultraHdrGainMap, float gainMapScale,
                          const std::function<void(Size, const uint32_t*)>& writeOutput);

// Merged, already black/white-normalized binary16 samples from ESD4D.
std::vector<std::uint32_t> renderMergedLinear(gpu::ComputeContext&, Size,
                                              const std::vector<std::uint16_t>& merged, const BayerSettings&,
                                              const LinearSettings&);

// Starts at the Bayer2Float output boundary. Neutral and blackLevel are in
// the domains passed to the Java demosaic nodes. Returns packed RGBA16F.
std::vector<std::uint32_t> renderLinear(gpu::ComputeContext& context, Size image,
                                        const std::vector<float>& calibratedCfa, const LinearSettings& settings);
} // namespace photon::post
