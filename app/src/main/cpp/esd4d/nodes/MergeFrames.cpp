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

    TUNABLE("Merge", "CFA residual fusion",
            "Experimental Halide merge without gyro: 0 keeps the selected sampler; 0.5 tests regularized "
            "CFA residual reconstruction at 1x. Uses one interpolated motion vector and retains robust "
            "merge rejection. Higher values can amplify noise and ringing",
            0, 1, 0.05)
    float cfaResidualFusion = 0.0f;

    TUNABLE_OPTION("Merge", "Merge type",
            "Vulkan burst merge. Current uses the configured sampler and robustness settings. "
            "CFA coverage gathers same-color Bayer samples and weights each frame by coverage and robust agreement")
    MergeType mergeType = MergeType::current;

    TUNABLE_OPTION("Merge", "CFA residual robustness",
            "Track locally accepted frame weights to reduce unmerged blotches, independently of CFA "
            "residual fusion strength. Off restores the original robustness for comparison")
    bool cfaResidualRobustness = true;

    TUNABLE_OPTION("Merge", "Export denoiser support", "Retain effective sample counts for sparse kernelDenoise v3 on equal-exposure robust Bayer bursts")
    bool exportDenoiseSupport = true;

    TUNABLE_OPTION("Merge", "Mapped Vulkan Bayer input",
            "Let integrated Vulkan GPUs read each alternate Bayer frame directly from its mapped buffer. "
            "Disable to compare with staged uploads")
    bool mappedBayerInput = false;

    TUNABLE("Merge", "Network merge noise multiplier",
            "Scales the noise model fed to the kernel network",
            0.1, 20.0, 0.05)
    float noiseMpy = 1.0f;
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
#include <thread>
#include <utility>

namespace photon::esd4d {
namespace {
class MergeFrames final : public BurstNode {
    void run(BurstState&) override;
};

using WarpShader = shaders::warp;
using CombineShader = shaders::combine;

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

gpu::ShaderAsset<CombineShader> combineShader(CombineMode mode) {
    // CFA coverage uses combine_pooled.comp with CFA_COVERAGE enabled.
    if (mode == CombineMode::coverage) return assets::combine_coverage;
    if (mode == CombineMode::scheduled) return assets::combine_scheduled;
    // The robust shader is combine_pooled.comp on Android and combine.comp on desktop.
    return assets::combine;
}

template <class Program>
void setWarpParameters(Program& warp, const Geometry& g, const Warp& field, float exposure) {
    WarpShader::Parameters p{};
    p.rawHalf = {g.rawHalfWidth, g.rawHalfHeight};
    p.cfaShift = {g.shiftX, g.shiftY};
    p.alignmentSize = {field.fieldWidth, field.fieldHeight};
    p.tileSize = field.tile;
    p.exposure = exposure;
    p.cfaResidualStrength = field.residualStrength;
    p.cfaNoiseS = field.sensorNoiseS;
    p.cfaNoiseO = field.sensorNoiseO;
    for (int col = 0; col < 3; ++col)
        std::copy_n(field.homography.data() + 3 * col, 3, p.gyroHomography[col].begin());
    warp.setVars(p);
}

template <class Program>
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
    combine.setVar(CombineShader::weight, 1.f / frame.exposureCount);
}
} // namespace

void MergeFrames::run(BurstState& state) {
    const auto& options = state.options;
    const auto& settings = options.tunables;
    const auto& geometry = state.result.geometry;
    const auto noise = state.result.appliedNoise;
    state.result.kernelSigma = settings.noiseMpy * std::sqrt(.5 * noise.s + noise.o);
    state.result.kernelMap = inferKernelMap(state.context, std::exchange(state.reference.guide, {}),
                                            kernelLumaWidth(geometry), geometry.rawHalfHeight + geometry.shiftY,
                                            state.result.kernelSigma);
    state.mark("GenerateKernelMap");

    auto& alignment = state.alignment.value();
    const auto mode = combineMode(settings.cfaResidualRobustness, settings.mergeType == MergeType::cfaCoverage);
    const auto combineAsset = combineShader(mode);
    const bool track = mode == CombineMode::robust && settings.exportDenoiseSupport && state.frames.size() > 1 &&
        std::all_of(state.frames.begin(), state.frames.end(), [&](const BurstFrame& f) {
            return f.layerMultiplier == state.frames.front().layerMultiplier;
        });
    auto queue = std::make_shared<MergeQueue>(state.context, geometry, std::exchange(state.reference.quads, {}),
                     state.result.kernelMap, mode, settings.mappedBayerInput, track, bool(options.inspectMerge));
    alignment.attachQueue(queue.get(), state.reference.exposure);
    state.mark("referenceUpload");
    alignment.releaseReferenceForMerge();
    const float strength = std::exp2(options.mergeStrength);
    const float noiseS = float(std::max(noise.s * strength, 1e-10));
    const float noiseO = float(std::max(noise.o * strength, 1e-10));
    state.mark("releaseReference");

    while (auto matched = alignment.awaitNextFrame()) {
        state.mark("alignmentWait");
        const auto& frame = matched->frame;
        auto& field = matched->warp;
        if (state.useHalide) {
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
        auto gpu = queue->beginFrame(&field, noiseS, noiseO, exposure, options.mergeGpuTimings);

        // warp.comp projects the alternate into the reference CFA coordinates.
        gpu.mark("warp");
        auto warp = gpu.useProgram(gpu.warpPass, warpShader(field, mode == CombineMode::coverage));
        setWarpParameters(warp, gpu.geometry, field, exposure);
        warp.bindInputs(WarpShader::Source(gpu.source), WarpShader::Accumulator(gpu.previous),
                        WarpShader::Motion(gpu.motion))
            .writeTo(WarpShader::Destination(gpu.aligned));
        gpu.makeReadable(gpu.aligned);

        gpu.mark("combine");
        auto combine = gpu.useProgram(gpu.combinePass, combineAsset);
        setCombineParameters(combine, gpu, noiseS, noiseO, exposure);
        combine.bindInputs(CombineShader::Base(gpu.previous), CombineShader::Aligned(gpu.aligned),
                           CombineShader::Support(gpu.support), CombineShader::KernelMap(gpu.kernelMap))
               .writeTo(CombineShader::Output(gpu.next));
        const float weight = 1.f / gpu.exposureCount;
        queue->submit(gpu);
        if (options.inspectMerge) {
            queue->wait();
            std::vector<std::shared_ptr<kp::Memory>> planes{gpu.previous, gpu.aligned, gpu.next};
            auto readback = gpu.gpu.sequence();
            readback->record<kp::OpMemoryBarrier>(planes, vk::AccessFlagBits::eShaderWrite,
                vk::AccessFlagBits::eTransferRead, vk::PipelineStageFlagBits::eComputeShader,
                vk::PipelineStageFlagBits::eTransfer);
            readback->eval<kp::OpSyncLocal>(planes);
            options.inspectMerge(matched->index, weight, noiseS, noiseO,
                                 gpu.previous->data(), gpu.aligned->data(), gpu.next->data());
        }
        state.mark("recordAndSubmit");
        matched.reset();
        state.mark("releaseFrame");
    }
    state.mark("alignmentWait");
    if (auto* timings = options.timings) {
        timings->add("packBayer", CaptureTimings::Duration(queue->packNanos()));
        timings->add("reuseSlotWait", CaptureTimings::Duration(queue->acquireNanos()));
    }
    state.result.normalizedBayer = queue->normalizedBayer(options.timings);
    state.mark("unpackOutput");
    if (track) {
        auto info = std::make_shared<DenoiseSupport>();
        info->width = geometry.rawHalfWidth + geometry.shiftX;
        info->height = geometry.rawHalfHeight + geometry.shiftY;
        info->frames = int(state.frames.size());
        info->singleFrameNoise = {float(noise.s), float(noise.o)};
        info->effective = queue->effectiveCounts();
        state.result.denoiseSupport = std::move(info);
        state.mark("exportDenoiseSupport");
    }
    // Destroying the queue waits slot fences and frees its tensors. The
    // merged output is already read back above, so do that off the burst
    // critical path instead of stalling the next stages on teardown.
    try {
        std::thread([owned = std::move(queue)]() mutable {}).detach();
    } catch (...) {
    }
}

// Packed replay may supply samples that are already aligned.
void mergeStagedFrame(MergeQueue& queue, CombineMode mode, const Warp* field, float noiseS, float noiseO,
                      float exposure, CaptureTimings* gpuTimings) {
    auto gpu = queue.beginFrame(field, noiseS, noiseO, exposure, gpuTimings);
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
        warp.bindInputs(WarpShader::Source(gpu.source), WarpShader::Accumulator(gpu.previous),
                        WarpShader::Motion(gpu.motion))
            .writeTo(WarpShader::Destination(gpu.aligned));
        gpu.makeReadable(gpu.aligned);
        samples = gpu.aligned;
    }
    gpu.mark("combine");
    auto combine = gpu.useProgram(gpu.combinePass, combineShader(mode));
    setCombineParameters(combine, gpu, noiseS, noiseO, exposure);
    combine.bindInputs(CombineShader::Base(gpu.previous), CombineShader::Aligned(samples),
                       CombineShader::Support(gpu.support), CombineShader::KernelMap(gpu.kernelMap))
           .writeTo(CombineShader::Output(gpu.next));
    queue.submit(gpu);
}

PHOTON_NODE(MergeFrames, ());
} // namespace photon::esd4d
#endif // PHOTON_DISCOVER_TUNABLES
