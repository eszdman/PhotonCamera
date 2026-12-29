#ifndef PHOTON_ESD4D_MERGEFRAMES_NODE
#define PHOTON_ESD4D_MERGEFRAMES_NODE

#include "framework/tuning/Annotations.hpp"

namespace photon::esd4d {

enum class HalideMergeSampling {
    cubic TUNABLE_LABEL("CFA cubic (sharp subpixel)"),
    bilinear TUNABLE_LABEL("CFA bilinear (subpixel)"),
    lanczos2 TUNABLE_LABEL("CFA Lanczos-2"),
    nearest TUNABLE_LABEL("Texel nearest (rounded)"),
    texel TUNABLE_LABEL("Texel legacy (floor)"),
};

enum class MergeType {
    current TUNABLE_LABEL("Current"),
    cfaCoverage TUNABLE_LABEL("CFA coverage"),
    rapid TUNABLE_LABEL("Rapid"),
    phased TUNABLE_LABEL("Phased"),
};

struct MergeFramesSettings {
    TUNABLE_OPTION("Alignment", "Halide merge sampling",
            "Without gyro: cubic and Lanczos preserve fine detail; bilinear smooths more. Interpolated "
            "greens share their physical quincunx lattice while retaining distinct CFA positions. "
            "Residual fusion uses the matching sampling model")
    HalideMergeSampling halideMergeSampling = HalideMergeSampling::lanczos2;

    TUNABLE_OPTION("Alignment", "Halide interpolate motion",
            "Experimental: interpolate vectors at their patch centers and sample the CFA once, instead of "
            "blending four warped samples")
    bool halideInterpolateMotion = false;

    TUNABLE("Merge", "Noise Merging",
            "Adjust the merge noise model in stops. Each additional stop doubles the assumed noise variance",
            -4, 8, 0.1)
    float mergeStrength = 0.0f;

    TUNABLE("Merge", "CFA residual fusion",
            "Experimental Halide merge without gyro: 0 keeps the selected sampler; 0.5 tests regularized "
            "CFA residual reconstruction at 1x. Uses one interpolated motion vector and retains robust "
            "merge rejection. Higher values can amplify noise and ringing",
            0, 1, 0.05)
    float cfaResidualFusion = 0.0f;

    TUNABLE_OPTION("Merge", "Merge type",
            "Vulkan burst merge. Current uses the configured sampler and robustness settings. "
            "CFA coverage weights same-color samples by coverage and agreement. "
            "Rapid reconstructs directly from subpixel Bayer samples along edges. "
            "Phased combines Rapid detail with a steadier merge in noisy areas. Uses more GPU time and memory")
    MergeType mergeType = MergeType::phased;

    TUNABLE_OPTION("Merge", "CFA residual robustness",
            "Track locally accepted frame weights to reduce unmerged blotches, independently of CFA "
            "residual fusion strength. Off restores the original robustness for comparison")
    bool cfaResidualRobustness = true;

    TUNABLE_OPTION("Merge", "Spatial noise normalization",
            "Normalizes noise in the output RAW so grain stays consistent even where fewer frames contribute. "
            "Works with Phased and Rapid, including mixed exposures")
    bool motionNoiseCleanup = true;

    TUNABLE_OPTION("Merge", "Export denoiser support",
            "Pass local frame counts from equal-exposure bursts to Tangent Detail and other supported denoisers. "
            "Skipped when spatial noise normalization is applied")
    bool exportDenoiseSupport = true;

    TUNABLE_OPTION("Merge", "Mapped Vulkan Bayer input (legacy)",
            "Retained for replay compatibility. Image-based merge always stages Bayer uploads")
    bool mappedBayerInput = false;

    TUNABLE("Merge", "Network merge noise multiplier",
            "Scales the noise model fed to the kernel network",
            0.1, 20.0, 0.05)
    float noiseMpy = 1.0f;

    TUNABLE_OPTION("Merge", "Extended precision",
            "Keep running estimates in 32-bit float for long bursts, including both Phased estimates. "
            "Uses more GPU memory and bandwidth. Output remains 16-bit float")
    bool extendedPrecision = false;
};

} // namespace photon::esd4d
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "BurstPipeline.hpp"
#include "EsdShaders.hpp"
#include "KernelMap.hpp"
#include "esd4d/MergeQueue.hpp"
#include <algorithm>
#include <cmath>
#include <utility>

namespace photon::esd4d {
namespace {
class MergeFrames final : public BurstNode {
    void run(BurstState&) override;
};

using WarpShader = shaders::warp;

gpu::ShaderAsset<shaders::warp> warpShader(const Warp& warp, bool cfaCoverage) {
    using namespace assets;
    if (warp.motionModel == MotionModel::flowNet) return cfaCoverage ? warp_coverage_flow : warp_flow;
    if (warp.motionModel == MotionModel::gyro) return cfaCoverage ? warp_coverage_gyro : warp_gyro;
    if (cfaCoverage) return warp_coverage;

    auto fieldVariant = [&](auto tiles, auto interpolated, auto residual) {
        if (warp.residualStrength > 0) return residual;
        return warp.interpolateMotion ? interpolated : tiles;
    };
    switch (warp.sampling) {
    case HalideMergeSampling::texel: return warp_floor;
    case HalideMergeSampling::nearest: return fieldVariant(warp_1_0, warp_1_1, warp_1_residual);
    case HalideMergeSampling::bilinear: return fieldVariant(warp_2_0, warp_2_1, warp_2_residual);
    case HalideMergeSampling::cubic: return fieldVariant(warp_3_0, warp_3_1, warp_3_residual);
    case HalideMergeSampling::lanczos2: return fieldVariant(warp_4_0, warp_4_1, warp_4_residual);
    }
    throw std::invalid_argument("Unknown CFA sampler");
}

template <class Asset>
Asset combineShader(CombineMode mode, Asset robust, Asset coverage, Asset scheduled) {
    if (mode == CombineMode::coverage) return coverage;
    return mode == CombineMode::scheduled ? scheduled : robust;
}

template <class Parameters>
void setMotion(Parameters& p, const Geometry& g, const Warp& field, float exposure) {
    p.rawHalf = {g.rawHalfWidth, g.rawHalfHeight};
    p.cfaShift = {g.shiftX, g.shiftY};
    p.alignmentSize = {field.fieldWidth, field.fieldHeight};
    p.tileSize = field.tile;
    p.exposure = exposure;
    p.cfaNoiseS = field.sensorNoiseS;
    p.cfaNoiseO = field.sensorNoiseO;
    for (int col = 0; col < 3; ++col)
        std::copy_n(field.homography.data() + 3 * col, 3, p.gyroHomography[col].begin());
}

template <class Program>
void setWarpParameters(Program& warp, const Geometry& g, const Warp& field, float exposure) {
    WarpShader::Parameters p{};
    setMotion(p, g, field, exposure);
    p.cfaResidualStrength = field.residualStrength;
    warp.setVars(p);
}

template <class CombineShader, class Program>
void setCombineParameters(Program& combine, const MergeQueue::Recording& frame, float noiseS, float noiseO,
                          float exposure) {
    const auto& g = frame.geometry;
    combine.setVar(CombineShader::rawHalf, {g.rawHalfWidth, g.rawHalfHeight});
    combine.setVar(CombineShader::cfaShift, {g.shiftX, g.shiftY});
    combine.setVar(CombineShader::kernelSize, {g.kernelWidth, g.kernelHeight});
    combine.setVar(CombineShader::noiseS, noiseS);
    combine.setVar(CombineShader::noiseO, noiseO);
    combine.setVar(CombineShader::exposure, exposure);
    combine.setVar(CombineShader::frameIndex, frame.frameIndex);
    combine.setVar(CombineShader::squaredSupportEnabled, uint32_t(frame.trackSupport));
    combine.setVar(CombineShader::weight, 1.f / frame.exposureCount);
}
void recordRapid(MergeQueue::Recording& gpu, const Warp& field, float noiseS, float noiseO, float exposure) {
    gpu.mark("rapid");
    using ProxyPass = shaders::rapid_proxy;
    const auto proxyAsset = field.motionModel == MotionModel::flowNet ? assets::rapid_proxy_flow :
                            field.motionModel == MotionModel::gyro ? assets::rapid_proxy_gyro : assets::rapid_proxy;
    ProxyPass::Parameters params{};
    setMotion(params, gpu.geometry, field, exposure);
    auto proxy = gpu.useProgram(gpu.proxyPass, proxyAsset);
    proxy.setVars(params);
    proxy.bindInputs(ProxyPass::Base(gpu.previous), ProxyPass::Source(gpu.source), ProxyPass::Motion(gpu.motion))
         .writeTo(ProxyPass::Proxy(gpu.aligned));
    gpu.syncProxy();

    auto variant = [&](auto tiles, auto flow, auto gyro) {
        return field.motionModel == MotionModel::flowNet ? flow : field.motionModel == MotionModel::gyro ? gyro : tiles;
    };
    recordPrecision(gpu.extendedPrecision,
                    variant(assets::rapid, assets::rapid_flow, assets::rapid_gyro),
                    variant(assets::rapid_fp32, assets::rapid_flow_fp32, assets::rapid_gyro_fp32),
                    [&](auto shader, auto asset) {
        using T = decltype(shader);
        typename T::Parameters p{};
        setMotion(p, gpu.geometry, field, exposure);
        p.noiseS = noiseS;
        p.noiseO = noiseO;
        p.frameIndex = gpu.frameIndex;
        p.squaredSupportEnabled = gpu.trackSupport;
        auto merge = gpu.useProgram(gpu.combinePass, asset);
        merge.setVars(p);
        merge.bindInputs(T::Base(gpu.previous), T::Source(gpu.source), T::Motion(gpu.motion),
                         T::Reference(gpu.rapid.reference), T::Stencil(gpu.rapid.stencil), T::Proxy(gpu.aligned),
                         T::Support(gpu.support), T::SquaredSupport(gpu.squaredSupport))
             .writeTo(T::Output(gpu.next));
    });
    if (gpu.guardNext) gpu.syncProxy(); // Finish all stencil reads before warp overwrites aligned.
}

void recordWarpAndCombine(MergeQueue::Recording& gpu, CombineMode mode, const Warp* field,
                          float noiseS, float noiseO, float exposure) {
    auto samples = gpu.source;
    if (field) {
        gpu.mark("warp");
        auto warp = gpu.useProgram(gpu.warpPass, warpShader(*field, mode == CombineMode::coverage));
        setWarpParameters(warp, gpu.geometry, *field, exposure);
        // Packed replay can supply just the merge noise model, including for an identity warp.
        if (mode == CombineMode::coverage && field->sensorNoiseS == 0 && field->sensorNoiseO == 0) {
            warp.setVar(WarpShader::cfaNoiseS, noiseS);
            warp.setVar(WarpShader::cfaNoiseO, noiseO);
        }
        warp.bindInputs(WarpShader::Source(gpu.source), WarpShader::Accumulator(gpu.guardNext ? gpu.guardPrevious : gpu.previous),
                        WarpShader::Motion(gpu.motion), WarpShader::DestinationCoverage(gpu.alignedCoverage))
            .writeTo(WarpShader::Destination(gpu.aligned));
        gpu.publishWarp();
        samples = gpu.aligned;
    }
    if (mode == CombineMode::phased) {
        gpu.mark("phasedGuard");
        recordPrecision(gpu.extendedPrecision, assets::phased_guard, assets::phased_guard_fp32, [&](auto shader, auto asset) {
            using Guard = decltype(shader);
            auto guard = gpu.useProgram(gpu.guardPass, asset);
            guard.setVar(Guard::rawHalf, {gpu.geometry.rawHalfWidth, gpu.geometry.rawHalfHeight});
            guard.setVar(Guard::cfaShift, {gpu.geometry.shiftX, gpu.geometry.shiftY});
            guard.setVar(Guard::noiseS, noiseS);
            guard.setVar(Guard::noiseO, noiseO);
            guard.setVar(Guard::exposure, exposure);
            guard.setVar(Guard::frameIndex, gpu.frameIndex);
            guard.bindInputs(Guard::Base(gpu.guardPrevious), Guard::Aligned(samples),
                             Guard::Stencil(gpu.rapid.stencil), Guard::Support(gpu.guardSupport),
                             Guard::SquaredSupport(gpu.guardSquares)).writeTo(Guard::Output(gpu.guardNext));
        });
        return;
    }
    gpu.mark("combine");
    recordPrecision(gpu.extendedPrecision,
                    combineShader(mode, assets::combine, assets::combine_coverage, assets::combine_scheduled),
                    combineShader(mode, assets::combine_fp32, assets::combine_coverage_fp32, assets::combine_scheduled_fp32),
                    [&](auto shader, auto asset) {
        using CombineShader = decltype(shader);
        auto combine = gpu.useProgram(gpu.combinePass, asset);
        setCombineParameters<CombineShader>(combine, gpu, noiseS, noiseO, exposure);
        combine.bindInputs(CombineShader::Base(gpu.previous), CombineShader::Aligned(samples),
                           CombineShader::Support(gpu.support), CombineShader::KernelMap(gpu.kernelMap),
                           CombineShader::AlignedCoverage(gpu.alignedCoverage), CombineShader::LaneSupport(gpu.laneSupport),
                           CombineShader::SquaredSupport(gpu.squaredSupport))
               .writeTo(CombineShader::Output(gpu.next));
    });
}
} // namespace

void MergeFrames::run(BurstState& state) {
    const auto& options = state.options;
    const auto& settings = options.tunables;
    const auto& geometry = state.result.geometry;
    const auto noise = state.result.appliedNoise;
    const bool phased = settings.mergeType == MergeType::phased;
    const bool useRapid = phased || settings.mergeType == MergeType::rapid;
    const auto mode = phased ? CombineMode::phased : useRapid ? CombineMode::rapid :
        combineMode(settings.cfaResidualRobustness, settings.mergeType == MergeType::cfaCoverage);
    if (!useRapid) {
        state.result.kernelSigma = settings.noiseMpy * std::sqrt(.5 * noise.s + noise.o);
        state.result.kernelMap = inferKernelMap(state.context, state.reference.guide, kernelLumaWidth(geometry),
                                                geometry.rawHalfHeight + geometry.shiftY, state.result.kernelSigma);
        state.mark("GenerateKernelMap");
    }
    std::exchange(state.reference.guide, {});

    auto& alignment = state.alignment.value();
    const bool multi = state.frames.size() > 1;
    const bool cleanup = useRapid && settings.motionNoiseCleanup && multi;
    // Only the exported denoiser support assumes uniform exposure. Cleanup
    // uses the merge's local weights directly on the GPU for any burst.
    const bool exportCounts = !cleanup && multi && supportsCounts(mode) && settings.exportDenoiseSupport &&
        std::all_of(state.frames.begin(), state.frames.end(), [&](const BurstFrame& f) {
            return f.layerMultiplier == state.frames.front().layerMultiplier;
        });
    MergeQueue queue(state.context, geometry, std::exchange(state.reference.quads, {}),
                     state.result.kernelMap, mode, exportCounts || cleanup, float(noise.s), float(noise.o),
                     options.timings, options.mergeGpuTimings, settings.extendedPrecision);
    state.mark(useRapid ? "submitAndWaitRapidCache" : "referenceUpload");
    alignment.releaseReferenceForMerge();
    const float strength = std::exp2(settings.mergeStrength);
    const float noiseS = float(std::max(noise.s * strength, 1e-10));
    const float noiseO = float(std::max(noise.o * strength, 1e-10));
    state.mark("releaseReference");

    while (auto matched = alignment.awaitNextFrame()) {
        state.mark("alignmentWait");
        const auto& frame = matched->frame;
        queue.packBayer(options.sensor, frame.pixels, frame.format, state.reference.exposure, options.timings);
        // The queue now owns a separate packed copy; only metadata is needed below.
        alignment.releasePixels(*matched);
        auto& field = matched->warp;
        if (phased) {
            // The stable branch blends four warped samples, not four vectors.
            field.sampling = HalideMergeSampling::lanczos2;
            field.interpolateMotion = false;
            field.residualStrength = 0;
        } else if (state.useHalide) {
            field.sampling = settings.halideMergeSampling;
            field.interpolateMotion = settings.halideInterpolateMotion;
            field.residualStrength = settings.cfaResidualFusion;
        }
        if (!options.motion && frame.homography) {
            field.motionModel = MotionModel::gyro;
            field.homography = *frame.homography;
        }
        field.sensorNoiseS = float(noise.s);
        field.sensorNoiseO = float(noise.o);
        const float exposure = frame.exposure();
        if (options.inspectMotion) options.inspectMotion(matched->index, field);
        auto gpu = queue.beginFrame(&field, noiseS, noiseO, exposure, options.mergeGpuTimings);

        if (useRapid) recordRapid(gpu, field, noiseS, noiseO, exposure);
        if (!useRapid || phased) recordWarpAndCombine(gpu, mode, &field, noiseS, noiseO, exposure);
        const float weight = 1.f / gpu.exposureCount;
        queue.submit(gpu);
        if (options.inspectMerge) {
            auto planes = queue.inspect(gpu);
            options.inspectMerge(matched->index, weight, noiseS, noiseO,
                                 planes[0]->data(), planes[1]->data(), planes[2]->data());
        }
        state.mark("recordAndSubmit");
        matched.reset();
        state.mark("releaseFrame");
    }
    auto output = alignment.takeOutputPlane();
    state.mark("alignmentWait");
    if ((phased && state.frames.size() > 1) || cleanup) {
        queue.finishFusion(float(noise.s), float(noise.o), cleanup, options.timings, options.mergeGpuTimings);
        state.mark(cleanup ? "finishFusion" : "phasedSelect");
    }
    state.result.normalizedBayer = queue.normalizedBayer(options.timings, std::move(output));
    state.mark("unpackOutput");
    if (exportCounts) {
        auto info = std::make_shared<DenoiseSupport>();
        info->width = geometry.rawHalfWidth + geometry.shiftX;
        info->height = geometry.rawHalfHeight + geometry.shiftY;
        info->frames = int(state.frames.size());
        info->singleFrameNoise = {float(noise.s), float(noise.o)};
        info->effective = queue.effectiveCounts();
        state.result.denoiseSupport = std::move(info);
        state.mark("exportDenoiseSupport");
    }
}

// Packed replay may supply samples that are already aligned.
void mergeStagedFrame(MergeQueue& queue, CombineMode mode, const Warp* field, float noiseS, float noiseO,
                      float exposure, CaptureTimings* gpuTimings) {
    auto gpu = queue.beginFrame(field, noiseS, noiseO, exposure, gpuTimings);
    recordWarpAndCombine(gpu, mode, field, noiseS, noiseO, exposure);
    queue.submit(gpu);
}

PHOTON_NODE(MergeFrames, ());
} // namespace photon::esd4d
#endif // PHOTON_DISCOVER_TUNABLES
