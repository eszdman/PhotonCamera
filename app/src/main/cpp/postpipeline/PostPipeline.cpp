//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_PIPELINE_SETTINGS
#define PHOTON_POST_PIPELINE_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct PostPipeline {
    // Keep the original preference key and numeric values for existing profiles.
    enum class BayerMethod {
        tca3fast TUNABLE_LABEL("TCA3Fast"),
        tca4pyr TUNABLE_LABEL("TCA4Pyr"),
        amaze TUNABLE_VALUE("1") TUNABLE_LABEL("AMaZE"),
        legacy TUNABLE_VALUE("0") TUNABLE_LABEL("Legacy (compatibility)")
    };

    TUNABLE_OPTION("Demosaic", "Demosaicing Method",
            "Choose how to reconstruct color from Bayer RAW. TCA3Fast prioritizes speed. "
            "TCA4Pyr uses multiple scales to reduce false color and moiré in fine textures.")
    BayerMethod demosaicingMethod = BayerMethod::tca3fast;

    enum class Denoiser {
        // Keep the default first: retired preference values resolve to the first choice.
        tangentDetail TUNABLE_VALUE("tangent_detail") TUNABLE_LABEL("Tangent Detail"),
        esd3d2 TUNABLE_LABEL("ESD3D2"),
        kernelV3 TUNABLE_VALUE("kernel_v3") TUNABLE_LABEL("kernelDenoise v3")
    };

    TUNABLE_OPTION("Denoise", "Denoiser",
            "Filter used when capture noise reduction is enabled. Tangent Detail follows edges and protects "
            "fine color texture. It uses local frame counts from the merge when available")
    Denoiser denoiser = Denoiser::tangentDetail;

    enum class TonePipeline {
        curve TUNABLE_LABEL("Curve (exposure curve into Initial)"),
        modern TUNABLE_VALUE("new") TUNABLE_LABEL("New (simplified)"),
        off TUNABLE_LABEL("Off (linear passthrough)")
    };

    TUNABLE_OPTION("Color & Tone", "Tone Pipeline",
            "Apply the exposure curve with Initial or ModernInitial, or pass through linear camera RGB")
    TonePipeline tonePipeline = TonePipeline::curve;

    enum class SharpeningType {
        deconvolution TUNABLE_LABEL("Capture deconvolution"),
        unsharp TUNABLE_LABEL("Unsharp mask"),
        off TUNABLE_LABEL("Off")
    };

    TUNABLE_OPTION("Sharpening", "Sharpening type",
            "Capture deconvolution restores linear detail; Unsharp mask uses the two post-tone sharpening stages; Off skips sharpening")
    SharpeningType sharpeningType = SharpeningType::deconvolution;

    TUNABLE("Upscale", "Upscale sharpen scale",
            "Scales sharpening strength for cropped captures",
            0.0f, 1.0f, 0.05f)
    float upscaleSharpenScale = 0.4f;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "PostGraph.hpp"
#include <algorithm>
#include <cmath>

namespace photon::post {

std::array<float, 3> LinearParameters::sensorGains() const {
    auto gains = whitePoint;
    for (float& gain : gains)
        gain = std::isfinite(gain) && gain > 0.f ? 1.f / gain : 1.f;
    return gains;
}

LinearSettings PostPipelineSettings::linearSettings() const {
    if (sensorMode == -2) return {linear, Demosaicing::quad};
    if (sensorMode == 4) return {linear, Demosaicing::monochrome};
    if (mergedRgb) return {linear, Demosaicing::mergedRgb};
    using Method = settings::PostPipeline::BayerMethod;
    if (graph.demosaicingMethod == Method::tca3fast) return {linear, Demosaicing::tca3fast};
    if (graph.demosaicingMethod == Method::tca4pyr) return {linear, Demosaicing::tca4pyr};
    if (graph.demosaicingMethod == Method::legacy) return {linear, Demosaicing::legacy};
    return {linear, Demosaicing::amaze};
}

namespace {
using Graph = settings::PostPipeline;

bool usesDenoiser(const LinearSettings& linear, const CaptureStages* capture, Graph::Denoiser denoiser) {
    return capture && linear.denoise && capture->settings.graph.denoiser == denoiser &&
        (usesBayerTiles(linear.demosaicing) || linear.demosaicing == Demosaicing::legacy ||
         linear.demosaicing == Demosaicing::mergedRgb);
}

bool hasPostNoise(const LinearSettings& linear) {
    return linear.noiseS > 0 || linear.noiseO > 0;
}

struct FinishDemosaic {
    bool submit;
    void run(PostState& s) const {
        // Recorded passes still own the Bayer input, CFA and tile scratch until the fence.
        s.cfa = {};
        if (submit) s.submitBatch(false);
    }
};
} // namespace

RgbaImage preparePostKernelMap(gpu::ComputeContext& context, Size image, const uint16_t* raw,
                               const LinearSettings& linear, const CaptureStages& capture) {
    const auto& p = capture.settings;
    const bool needsDenoiseMap = usesDenoiser(linear, &capture, Graph::Denoiser::kernelV3) && hasPostNoise(linear);
    const bool fresh = needsDenoiseMap && p.kernelDenoise.freshMap;
    if ((capture.cropped || needsDenoiseMap) && linear.demosaicing != Demosaicing::mergedRgb &&
        (p.kernelMap.pixels.empty() || fresh))
        return inferFreshKernelMap(context, image, raw, linear, p.kernelNet.singleSigmaMpy, needsDenoiseMap);
    return {};
}

PostGraph buildDefaultPipeline(const LinearStages* linear, const CaptureStages* capture,
                               const DisplayStages* display) {
    PostGraph nodes;

    if (linear) {
        const auto& settings = linear->settings;
        const bool kernelDenoise = usesDenoiser(settings, capture, Graph::Denoiser::kernelV3);
        const bool needsDenoiseMap = kernelDenoise && hasPostNoise(settings);
        if (linear->bayer && needsDenoiseMap && settings.demosaicing != Demosaicing::mergedRgb)
            nodes.add(node::KernelBayerRepair);
        if (linear->bayer) nodes.add(node::Bayer2Float, *linear->bayer, linear->offset);

        switch (settings.demosaicing) {
        case Demosaicing::tca4pyr:
        case Demosaicing::tca3fast:
        case Demosaicing::amaze:      nodes.add(node::Amaze); break;
        case Demosaicing::legacy:     nodes.add(node::Demosaic); break;
        case Demosaicing::quad:       nodes.add(node::DemosaicQuad); break;
        case Demosaicing::monochrome: nodes.add(node::MonoDemosaic); break;
        case Demosaicing::mergedRgb:  break;
        default: throw std::invalid_argument("Unknown demosaicing mode");
        }
        const bool tangent = usesDenoiser(settings, capture, Graph::Denoiser::tangentDetail);
        if (settings.demosaicing != Demosaicing::mergedRgb) {
            // With no denoiser, the next ABLC gather or linear readback already drains the batch.
            const bool denoise = (kernelDenoise || tangent) ? hasPostNoise(settings) : settings.esd3d.enabledFor(settings);
            nodes.add("FinishDemosaic", FinishDemosaic{denoise || (capture && !settings.blackLevels.enable)});
        }
        if (kernelDenoise) nodes.add(node::KernelDenoiseV3, capture->settings.kernelDenoise);
        else if (tangent) nodes.add(node::TangentDetail);
        else if (settings.esd3d.enabledFor(settings)) nodes.add(node::ESD3D2, settings.esd3d);
        if (settings.blackLevels.enable) {
            nodes.add(node::GatherHistogram, HistogramSource::rgb);
            nodes.add(node::ABLC);
        }
    }

    if (capture) {
        const auto& p = capture->settings;
        float strength = p.sharpening.amount * std::clamp((.2f + p.display.sharpness) / .2f, 0.f, 1.f);
        if (capture->cropped) strength *= p.graph.upscaleSharpenScale;
        if (p.graph.sharpeningType == Graph::SharpeningType::deconvolution && strength > 0 &&
            p.sharpening.iterations > 0 && p.sharpening.contrastRatio < 1)
            nodes.add(node::DeconvolutionSharpening, p.sharpening, strength);
        if (capture->hdrGainMap) nodes.add(node::CaptureSceneLuma, capture->work, p.display, p.tone);

        if (p.graph.tonePipeline != Graph::TonePipeline::off) {
            nodes.add(node::GatherHistogram, HistogramSource::rgb);
            nodes.add(node::AutoExposureCurve, p.tone);
        }
        switch (p.graph.tonePipeline) {
        case Graph::TonePipeline::curve:
            nodes.add(node::Initial, p.tone);
            break;
        case Graph::TonePipeline::modern:
            nodes.add(node::ModernInitial, p.tone);
            break;
        case Graph::TonePipeline::off:
            break;
        }
        if (capture->cropped) nodes.add(node::UpscaleCrop, p, capture->work);
    }

    if (display) {
        const auto& d = display->settings;
        const bool unsharp = display->graph.sharpeningType == Graph::SharpeningType::unsharp;
        if (d.localContrast.enabled) nodes.add(node::LocalLaplacian2, d);
        if (unsharp && d.captureSharpening) nodes.add(node::CaptureSharpening, d);
        if (d.aberration[0] || d.aberration[1]) nodes.add(node::CorrectingFlow, d);
        if (unsharp) nodes.add(node::Sharpen2, d);
        nodes.add(node::RotateWatermark, d, display->oriented, display->tenBit);
        if (capture && capture->hdrGainMap && display->tenBit)
            nodes.add(node::Quantize10);
        if (capture && capture->hdrGainMap) {
            nodes.add(node::GatherHistogram, HistogramSource::gainMap);
            nodes.add(node::RenderGainMap, capture->gainMapScale, *capture->hdrGainMap, capture->settings.tone.displayP3, display->tenBit);
        }
    }
    return nodes;
}

} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
