//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_PIPELINE_SETTINGS
#define PHOTON_POST_PIPELINE_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct PostPipeline {
    TUNABLE("Demosaic", "Demosaicing Method",
            "0 = Demosaic (compatibility mode), 1 = New demosaicing (better quality)",
            0.0f, 1.0f, 1.0f)
    int demosaicingMethod = 1;

    enum class Denoiser {
        esd3d2 TUNABLE_LABEL("ESD3D2"),
        kernelV3 TUNABLE_VALUE("kernel_v3") TUNABLE_LABEL("kernelDenoise v3"),
        kernelNetwork TUNABLE_VALUE("kernel_network") TUNABLE_LABEL("Kernel-guided network (revised)")
    };

    TUNABLE_OPTION("Denoise", "Denoiser", "Filter used when capture noise reduction is enabled")
    Denoiser denoiser = Denoiser::kernelNetwork;

    enum class TonePipeline {
        curve TUNABLE_LABEL("Curve (exposure curve into Initial)"),
        sky TUNABLE_LABEL("Sky (Headroom)"),
        modern TUNABLE_VALUE("new") TUNABLE_LABEL("New (simplified)"),
        off TUNABLE_LABEL("Off (linear passthrough)")
    };

    TUNABLE_OPTION("Color & Tone", "Tone Pipeline",
            "Curve: AutoExposureCurve bakes an exposure curve consumed by Initial; Sky: linear-histogram exposure + log-headroom tone mapping; Off: no tone/color stage")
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

    TUNABLE_OPTION("Debug", "Tiled Compare Harness",
            "Debug-only: compare tiled vs full-frame renders for bit-exactness (maxDiff must be 0). Consumed by the Phase-1 tile driver; inert until then.")
    bool debugTiledCompare = false;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "framework/post/PostGraph.hpp"
#include "nodes/ToneNodes.hpp"
#include <algorithm>

namespace photon::post {

PostGraph buildDefaultPipeline(const LinearStages* linear, const CaptureStages* capture,
                               const DisplayStages* display) {
    PostGraph nodes;

    if (linear) {
        const auto& settings = linear->settings;
        const bool network = capture && capture->settings.graph.denoiser == settings::PostPipeline::Denoiser::kernelNetwork;
        const bool kernelDenoise = capture && settings.denoise &&
            (network || capture->settings.graph.denoiser == settings::PostPipeline::Denoiser::kernelV3) &&
            (settings.demosaicing == Demosaicing::amaze || settings.demosaicing == Demosaicing::legacy ||
             settings.demosaicing == Demosaicing::mergedRgb);
        const bool needsDenoiseMap = kernelDenoise && (settings.noiseS > 0 || settings.noiseO > 0);
        if (capture && (capture->cropped || needsDenoiseMap) && settings.demosaicing != Demosaicing::mergedRgb &&
            (capture->settings.kernelMap.pixels.empty() || (needsDenoiseMap && !network && capture->settings.kernelDenoise.freshMap)))
            nodes.add<KernelNetPrep>("KernelNetPrep", capture->context, capture->merged, capture->settings.kernelNet.singleSigmaMpy, needsDenoiseMap);
        if (linear->bayer && needsDenoiseMap && settings.demosaicing != Demosaicing::mergedRgb)
            nodes.add<KernelBayerRepair>("KernelBayerRepair");
        if (linear->bayer) nodes.add<Bayer2Float>("Bayer2Float", *linear->bayer, linear->offset);

        switch (settings.demosaicing) {
        case Demosaicing::amaze:      nodes.add<Amaze>("Amaze"); break;
        case Demosaicing::legacy:     nodes.add<Demosaic>("Demosaic"); break;
        case Demosaicing::quad:       nodes.add<DemosaicQuad>("DemosaicQuad"); break;
        case Demosaicing::monochrome: nodes.add<MonoDemosaic>("MonoDemosaic"); break;
        case Demosaicing::mergedRgb:  break;
        default: throw std::invalid_argument("Unknown demosaicing mode");
        }
        if (kernelDenoise && network) nodes.add<KernelNetworkDenoise>("KernelNetworkDenoise");
        else if (kernelDenoise) nodes.add<KernelDenoiseV3>("KernelDenoiseV3", capture->settings.kernelDenoise);
        else if (settings.esd3d.enabledFor(settings)) nodes.add<ESD3D2>("ESD3D2", settings.esd3d);
        if (settings.blackLevels.enable) nodes.add<ABLC>("ABLC");
    }

    if (capture) {
        const auto& p = capture->settings;
        float strength = p.sharpening.amount * std::clamp((.2f + p.display.sharpness) / .2f, 0.f, 1.f);
        if (capture->cropped) strength *= p.display.cropSharpenScale;
        if (p.deconvolution && !p.display.unsharp && strength > 0 && p.sharpening.iterations > 0 &&
            p.sharpening.contrastRatio < 1)
            nodes.add<DeconvolutionSharpening>("DeconvolutionSharpening", p.sharpening, strength);
        if (capture->hdrGainMap) nodes.add<CaptureSceneLuma>("CaptureSceneLuma", capture->work, p.display);

        switch (p.tone.mode) {
        case ToneMode::off:
            nodes.add<LinearExposure>("LinearExposure", p.tone);
            break;
        case ToneMode::sky:
            nodes.add<LinearExposure>("LinearExposure", p.tone);
            nodes.add<HeadroomRender>("HeadroomRender", p.tone);
            break;
        case ToneMode::curve:
            nodes.add<AutoExposureCurve>("AutoExposureCurve", p.tone);
            nodes.add<Initial>("Initial", p.tone);
            break;
        case ToneMode::modern:
            nodes.add<AutoExposureCurve>("AutoExposureCurve", p.tone);
            nodes.add<ModernInitial>("ModernInitial", p.tone);
            break;
        }
        if (capture->cropped) nodes.add<UpscaleCrop>("UpscaleCrop", p, capture->work);
    }

    if (display) {
        const auto& d = display->settings;
        if (d.localContrast.enabled) nodes.add<LocalLaplacian2>("LocalLaplacian2", d);
        if (d.unsharp && d.captureSharpening) nodes.add<CaptureSharpening>("CaptureSharpening", d);
        if (d.aberration[0] || d.aberration[1]) nodes.add<CorrectingFlow>("CorrectingFlow", d);
        if (d.unsharp) nodes.add<Sharpen2>("Sharpen2", d);
        nodes.add<RotateWatermark>("RotateWatermark", d, display->sink);
        if (capture && capture->hdrGainMap)
            nodes.add<RenderGainMap>("RenderGainMap", display->sink, capture->settings.tone, capture->gainMapScale, *capture->hdrGainMap);
    }
    return nodes;
}

} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
