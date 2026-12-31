//
// Created by eszdman on 22.11.2026.
//

#include "MergeQueue.hpp"
#include "EsdShaders.hpp"
#include "esd4d/Bayer.hpp"
#include <algorithm>
#include <cmath>
#include <stdexcept>

namespace photon::esd4d {
namespace {
using Objects = std::vector<std::shared_ptr<kp::Memory>>;
using Access = vk::AccessFlagBits;
using Stage = vk::PipelineStageFlagBits;
using Layout = vk::ImageLayout;
using Type = kp::Memory::DataTypes;
constexpr auto host = kp::Memory::MemoryTypes::eHost;
constexpr auto shaderAccess = static_cast<Access>(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);

// Packed Bayer host words and RGBA16F texels have identical bytes, not identical
// Kompute element types/counts. Copy the bytes directly, without an FP conversion.
class StagedImageCopy final : public kp::OpBase {
  public:
    enum Direction { upload, download };
    StagedImageCopy(MergeImage image, std::shared_ptr<kp::Tensor> staging, Direction direction)
        : image_(std::move(image)), staging_(std::move(staging)), upload_(direction == upload) {
        if (image_->memorySize() != staging_->memorySize()) throw std::logic_error("Invalid merge staging extent");
    }
    void record(const vk::CommandBuffer& cmd) override {
        const auto layout = upload_ ? Layout::eTransferDstOptimal : Layout::eTransferSrcOptimal;
        const auto access = upload_ ? Access::eTransferWrite : Access::eTransferRead;
        image_->recordPrimaryImageBarrier(cmd, static_cast<Access>(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT),
            access, Stage::eAllCommands, Stage::eTransfer, layout);
        const vk::BufferImageCopy region(0, 0, 0, {vk::ImageAspectFlagBits::eColor, 0, 0, 1},
                                         {0, 0, 0}, {image_->getX(), image_->getY(), 1});
        if (upload_) {
            // Coherent host writes are visible on queue submission.
            cmd.copyBufferToImage(*staging_->getPrimaryBuffer(), *image_->getPrimaryImage(), layout, region);
        } else {
            cmd.copyImageToBuffer(*image_->getPrimaryImage(), layout, *staging_->getPrimaryBuffer(), region);
            staging_->recordPrimaryMemoryBarrier(cmd, Access::eTransferWrite, Access::eHostRead, Stage::eTransfer, Stage::eHost);
        }
        image_->recordPrimaryImageBarrier(cmd, access, shaderAccess, Stage::eTransfer, Stage::eComputeShader, Layout::eGeneral);
    }
    void preEval(const vk::CommandBuffer&) override {}
    void postEval(const vk::CommandBuffer&) override {}
  private:
    MergeImage image_;
    std::shared_ptr<kp::Tensor> staging_;
    bool upload_;
};

template <typename T>
auto stageRead(kp::Manager& gpu, kp::Sequence& sequence, const MergeImage& image) {
    auto staging = gpu.tensorT<T>(image->memorySize() / sizeof(T), kp::Memory::MemoryTypes::eHostRead);
    sequence.record(std::make_shared<StagedImageCopy>(image, staging, StagedImageCopy::download));
    return staging;
}

void betweenDispatches(kp::Sequence& sequence, const Objects& images) {
    sequence.record<kp::OpMemoryBarrier>(images, shaderAccess, shaderAccess, Stage::eComputeShader, Stage::eComputeShader);
}
// A uniform translation by whole Bayer quads leaves the sample lattice intact.
// Varying vectors blend neighboring warps even if each vector is integral.
// Called only after uploadMotion has checked the field size and layout.
bool resamplesCfa(const Warp& warp) {
    const auto& field = warp.field;
    // Tile xy stores the integer displacement; FlowNet xy is already in quads.
    const int offset = warp.motionModel == MotionModel::flowNet ? 0 : 2;
    float dx = field[offset], dy = field[offset + 1];
    if (warp.motionModel == MotionModel::gyro) {
        const auto& h = warp.homography;
        if (h[0] != 1 || h[1] != 0 || h[2] != 0 || h[3] != 0 || h[4] != 1 || h[5] != 0 || h[8] != 1)
            return true;
        // Homography translation is in full-resolution sensor pixels.
        dx += .5f * h[6];
        dy += .5f * h[7];
    }
    return dx != std::round(dx) || dy != std::round(dy) ||
           !std::equal(field.begin() + 4, field.end(), field.begin());
}

template <class Shader>
void convertAccumulator(kp::Manager& gpu, kp::Sequence& sequence, gpu::ShaderAsset<Shader> asset,
                        const MergeImage& input, const MergeImage& output) {
    const auto w = input->getX(), h = input->getY();
    TensorPass pass;
    auto convert = pass.useProgram(gpu, sequence, asset, w, h);
    convert.setVar(Shader::extent, {int(w), int(h)});
    convert.bindInputs(Shader::Input(input)).writeTo(Shader::Output(output));
}
} // namespace

MergeQueue::MergeQueue(gpu::ComputeContext& context, Geometry g, const PackedQuads& base,
                       const PackedQuads& kernels, CombineMode mode, bool trackDenoiseSupport,
                       float sensorS, float sensorO, CaptureTimings* wall, CaptureTimings* device, bool extended)
    : gpu(context.device()), geometry(g), packedWords(base.size()),
      trackSupport(mode == CombineMode::phased || (supportsCounts(mode) && trackDenoiseSupport)),
      extendedPrecision(extended) {
    const bool phased = mode == CombineMode::phased;
    const bool fused = phased || mode == CombineMode::rapid;
    const bool coverage = mode == CombineMode::coverage;
    checkMergeLimits(context, g, coverage || fused || extendedPrecision);
    const auto w = unsigned(g.rawHalfWidth + g.shiftX), h = unsigned(g.rawHalfHeight + g.shiftY);
    if (base.size() != std::uint64_t(w) * h * 2 ||
        (!fused && kernels.size() != std::uint64_t(g.kernelWidth) * g.kernelHeight * 2))
        throw std::invalid_argument("Packed quad buffer size mismatch");
    auto estimate = [&] {
        return extendedPrecision ? gpu.postImage(w, h, 4, Type::eFloat) : gpu.halfImage(w, h, 4);
    };
    for (auto& acc : accumulator) acc = estimate();
    const bool robust = mode != CombineMode::scheduled;
    support = gpu.postImage(robust ? w : 1, robust ? h : 1, fused ? 4 : 1, Type::eFloat);
    squaredSupport = gpu.postImage(trackSupport ? w : 1, trackSupport ? h : 1, fused ? 4 : 1, Type::eFloat);
    // Rapid writes its comparison proxy here. Phased reuses it for the guarded warp.
    aligned = gpu.halfImage(w, h, 4);
    Objects writable{accumulator[1], support, squaredSupport, aligned};
    if (extendedPrecision) writable.push_back(accumulator[0]);
    if (phased) {
        for (auto& acc : guarded) acc = estimate();
        guardSupport = gpu.postImage(w, h, 1, Type::eFloat);
        guardSquares = gpu.postImage(w, h, 1, Type::eFloat);
        alignedCoverage = gpu.halfImage(1, 1, 4); // Unused warp descriptor.
        writable.insert(writable.end(), {guarded[0], guarded[1], guardSupport, guardSquares, alignedCoverage});
    }
    if (fused) {
        rapid = {gpu.halfImage(w, h, 4), gpu.postImage(w, h, 4, Type::eFloat)};
        writable.insert(writable.end(), {rapid.reference, rapid.stencil});
    } else {
        kernelMap = gpu.halfImage(g.kernelWidth, g.kernelHeight, 4);
        // Unused shader ports still get valid, format-matched descriptors.
        alignedCoverage = gpu.halfImage(coverage ? w : 1, coverage ? h : 1, 4);
        laneSupport = gpu.postImage(coverage ? w : 1, coverage ? h : 1, 4, Type::eFloat);
        writable.insert(writable.end(), {alignedCoverage, laneSupport});
    }
    if (fused && wall) wall->mark("allocateMergeImages");
    auto sequence = gpu.sequence();
    GpuTimings stamps(gpu, *sequence, fused ? device : nullptr);
    stamps.begin("referenceUpload");
    sequence->record<kp::OpMemoryBarrier>(writable, Access{}, shaderAccess, Stage::eTopOfPipe, Stage::eComputeShader);
    // eval() below completes the transfer before the first alternate is packed.
    // Reuse the same mapped allocation instead of freeing and re-allocating it.
    slots[0].upload = gpu.tensorT(base, host);
    // Use the idle FP16 warp target for the packed reference. Rapid's cache
    // still consumes the original half image, never a mismatched storage view.
    const auto reference = extendedPrecision ? aligned : accumulator[0];
    sequence->record(std::make_shared<StagedImageCopy>(reference, slots[0].upload, StagedImageCopy::upload));
    if (extendedPrecision) {
        convertAccumulator(gpu, *sequence, assets::expand_reference, reference, accumulator[0]);
        betweenDispatches(*sequence, {accumulator[0]});
    }
    TensorPass tensorPass, cachePass;
    if (fused) {
        if (wall) wall->mark("stageReference");
        stamps.begin("rapidCache");
        // The first alternate initializes support from unit mass, so its RGBA32F
        // storage is available for the reference tensor until the cache is frozen.
        using Tensor = shaders::rapid_tensor;
        auto tensor = tensorPass.useWorkgroups(gpu, *sequence, assets::rapid_tensor, {(w+15)/16, (h+7)/8, 1});
        tensor.setVar(Tensor::rawHalf, {g.rawHalfWidth, g.rawHalfHeight});
        tensor.setVar(Tensor::cfaShift, {g.shiftX, g.shiftY});
        tensor.setVar(Tensor::noiseS, sensorS);
        tensor.setVar(Tensor::noiseO, sensorO);
        tensor.bindInputs(Tensor::Base(reference)).writeTo(Tensor::Moments(support));
        betweenDispatches(*sequence, {support});
        // Freeze the guide before the ping-pong accumulator overwrites the reference.
        using Cache = shaders::rapid_cache;
        auto cache = cachePass.useWorkgroups(gpu, *sequence, assets::rapid_cache, {(w+15)/16, (h+7)/8, 1});
        cache.setVar(Cache::rawHalf, {g.rawHalfWidth, g.rawHalfHeight});
        cache.setVar(Cache::cfaShift, {g.shiftX, g.shiftY});
        cache.setVar(Cache::noiseS, sensorS);
        cache.setVar(Cache::noiseO, sensorO);
        cache.bindInputs(Cache::Base(reference), Cache::Moments(support), Cache::Stencil(rapid.stencil))
             .writeTo(Cache::Reference(rapid.reference));
        betweenDispatches(*sequence, {rapid.reference, rapid.stencil, support});
        stamps.endBatch();
        if (wall) wall->mark("recordRapidCache");
    } else {
        sequence->record(std::make_shared<StagedImageCopy>(kernelMap, gpu.tensorT(kernels, host), StagedImageCopy::upload));
    }
    sequence->eval();
    stamps.collect();
}

void MergeQueue::Slot::wait() {
    if (!pending) return;
    pending->evalAwait();
    if (timestamps) timestamps->collect();
    timestamps.reset();
    pending.reset();
}

void MergeQueue::wait() {
    for (auto& slot : slots) slot.wait();
}

MergeQueue::~MergeQueue() {
    for (auto& slot : slots) {
        try { slot.wait(); } catch (...) { /* Device lost during teardown. */ }
    }
}

std::uint32_t* MergeQueue::inputData(CaptureTimings* timings) {
    auto& slot = slots[frames % slots.size()];
    slot.wait();
    if (timings) timings->mark("reuseSlotWait");
    if (!slot.upload) slot.upload = gpu.tensorT<std::uint32_t>(packedWords, host);
    return slot.upload->data();
}

void MergeQueue::stagePacked(const PackedQuads& frame) {
    if (frame.size() != packedWords) throw std::invalid_argument("Invalid packed frame size");
    std::copy(frame.begin(), frame.end(), inputData());
}

void MergeQueue::packBayer(const Sensor& sensor, const std::vector<std::uint16_t>& pixels,
                          SampleFormat format, float referenceExposure, CaptureTimings* timings) {
    const auto g = geometryFor(sensor);
    if (g.rawHalfWidth != geometry.rawHalfWidth || g.rawHalfHeight != geometry.rawHalfHeight ||
        g.shiftX != geometry.shiftX || g.shiftY != geometry.shiftY)
        throw std::invalid_argument("Sensor geometry does not match the merge");
    auto* input = inputData(timings);
    if (timings) timings->mark("acquireUploadStaging");
    packBayerInto(sensor, pixels, format, referenceExposure, input, packedWords);
    if (timings) timings->mark("packBayer");
}

void MergeQueue::uploadMotion(kp::Sequence& sequence, Slot& slot, const Warp& warp) {
    const auto area = std::int64_t(warp.fieldWidth) * warp.fieldHeight;
    const auto dim = gpu.getDeviceProperties().limits.maxImageDimension2D;
    if (warp.fieldWidth < 1 || warp.fieldHeight < 1 || warp.tile < 1 || unsigned(warp.fieldWidth) > dim ||
        unsigned(warp.fieldHeight) > dim || area > INT32_MAX / 16 || std::uint64_t(area) * 4 != warp.field.size() ||
        !std::isfinite(warp.residualStrength) || warp.residualStrength < 0 || warp.residualStrength > 1)
        throw std::invalid_argument("Invalid motion field or reconstruction strength");
    if (!slot.motion || slot.motion->getX() != unsigned(warp.fieldWidth) || slot.motion->getY() != unsigned(warp.fieldHeight)) {
        slot.motion = gpu.postImage(warp.fieldWidth, warp.fieldHeight, 4, Type::eFloat);
        slot.motionUpload = gpu.tensorT<float>(warp.field.size(), host);
    }
    std::copy(warp.field.begin(), warp.field.end(), slot.motionUpload->data());
    sequence.record(std::make_shared<StagedImageCopy>(slot.motion, slot.motionUpload, StagedImageCopy::upload));
}

MergeImage MergeQueue::recordInputUpload(kp::Sequence& sequence, Slot& slot, const Warp* warp) {
    if (warp) {
        uploadMotion(sequence, slot, *warp);
        if (!sourceFrame) sourceFrame = gpu.halfImage(accumulator[0]->getX(), accumulator[0]->getY(), 4);
    }
    // Unwarped replay uploads directly into the image consumed by combine.
    auto input = warp ? sourceFrame : aligned;
    sequence.record(std::make_shared<StagedImageCopy>(input, slot.upload, StagedImageCopy::upload));
    if (frames) {
        Objects written{accumulator[0], accumulator[1], support, squaredSupport, aligned};
        if (laneSupport) written.insert(written.end(), {alignedCoverage, laneSupport});
        if (guardSupport) written.insert(written.end(), {guarded[0], guarded[1], guardSupport, guardSquares});
        betweenDispatches(sequence, written);
    }
    return input;
}

void MergeQueue::Recording::syncProxy() {
    betweenDispatches(*sequence, {aligned});
}

void MergeQueue::Recording::publishWarp() {
    betweenDispatches(*sequence, {aligned, alignedCoverage});
}

MergeQueue::Recording MergeQueue::beginFrame(const Warp* warp, float noiseS, float noiseO, float exposure,
                                             CaptureTimings* gpuTimings) {
    if (!std::isfinite(noiseS) || noiseS < 0 || !std::isfinite(noiseO) || noiseO < 0 ||
        !std::isfinite(exposure) || exposure <= 0)
        throw std::invalid_argument("Invalid frame or noise/exposure parameters");
    const unsigned current = frames % slots.size();
    auto& slot = slots[current];
    auto sequence = gpu.sequence();
    std::unique_ptr<GpuTimings> stamps;
    if (gpuTimings) {
        stamps = std::make_unique<GpuTimings>(gpu, *sequence, gpuTimings);
        stamps->begin("upload");
    }
    auto input = recordInputUpload(*sequence, slot, warp);
    if (rapid.reference && trackSupport && warp && resamplesCfa(*warp)) ++resampledFrames;
    auto& count = exposure >= 0.95f ? longCount : shortCount;
    return {gpu, geometry, std::move(sequence), std::move(stamps),
            slot.proxyPass, slot.warpPass, slot.combinePass, slot.guardPass,
            input, accumulator[current], accumulator[1 - current], aligned, kernelMap, slot.motion, support,
            alignedCoverage, laneSupport, squaredSupport,
            frames ? guarded[current] : accumulator[0], guarded[1 - current], guardSupport, guardSquares,
            rapid, trackSupport, extendedPrecision, frames + 1, count};
}

void MergeQueue::submit(Recording& frame) {
    auto& slot = slots[frames % slots.size()];
    if (frame.timestamps) frame.timestamps->endBatch();
    slot.pending = frame.sequence->evalAsync();
    slot.timestamps = std::move(frame.timestamps);
    ++frame.exposureCount;
    ++frames;
}

PackedStaging MergeQueue::readAccumulator(CaptureTimings* timings) {
    wait();
    if (timings) timings->mark("finalQueueWait");
    auto sequence = gpu.sequence();
    auto image = accumulator[frames % accumulator.size()];
    // Selection and cleanup already emit packed half into aligned. Never
    // expose FP32 bit patterns through the packed ABI.
    if (extendedPrecision && image != aligned) {
        betweenDispatches(*sequence, {image, aligned});
        convertAccumulator(gpu, *sequence, assets::pack_accumulator, image, aligned);
        image = aligned;
    }
    auto staging = stageRead<uint32_t>(gpu, *sequence, image);
    sequence->eval();
    return staging;
}

std::array<PackedStaging, 3> MergeQueue::inspect(const Recording& frame) {
    wait();
    auto sequence = gpu.sequence();
    auto previous = frame.guardNext ? frame.guardPrevious : frame.previous;
    auto next = frame.guardNext ? frame.guardNext : frame.next;
    // Snapshot the warp first. Once copied, its image is free for both half
    // snapshots; StagedImageCopy barriers order each transfer before reuse.
    auto warp = stageRead<uint32_t>(gpu, *sequence, frame.aligned);
    auto snapshot = [&](const MergeImage& image) {
        if (!extendedPrecision) return stageRead<uint32_t>(gpu, *sequence, image);
        betweenDispatches(*sequence, {image});
        convertAccumulator(gpu, *sequence, assets::pack_accumulator, image, frame.aligned);
        return stageRead<uint32_t>(gpu, *sequence, frame.aligned);
    };
    std::array<PackedStaging, 3> staging{snapshot(previous), warp, snapshot(next)};
    sequence->eval();
    return staging;
}

MergeImage MergeQueue::recordRapidCounts(kp::Sequence& sequence, TensorPass& pass) {
    using Reduce = shaders::rapid_support;
    const auto w = support->getX(), h = support->getY();
    auto counts = gpu.postImage(w, h, 1, Type::eFloat);
    betweenDispatches(sequence, {support, squaredSupport});
    sequence.record<kp::OpMemoryBarrier>(Objects{counts}, Access{}, shaderAccess,
                                         Stage::eTopOfPipe, Stage::eComputeShader);
    auto reduce = pass.useProgram(gpu, sequence, assets::rapid_support, w, h);
    reduce.setVar(Reduce::rawHalf, {geometry.rawHalfWidth, geometry.rawHalfHeight});
    reduce.setVar(Reduce::cfaShift, {geometry.shiftX, geometry.shiftY});
    reduce.bindInputs(Reduce::Mass(support), Reduce::Squares(squaredSupport)).writeTo(Reduce::Effective(counts));
    return counts;
}

// Run selection and optional cleanup in the same submission. Phased reuses
// the dead reference and support planes, with no new full-frame allocations.
void MergeQueue::finishFusion(float sensorS, float sensorO, bool cleanup, CaptureTimings* wall, CaptureTimings* device) {
    wait();
    if (wall) wall->mark("mergeTailWait");
    if (!frames || !rapid.reference || !trackSupport || (!guardSupport && !cleanup))
        throw std::logic_error("Missing fusion estimates");
    const auto i = frames % accumulator.size();
    const auto w = support->getX(), h = support->getY();
    auto sequence = gpu.sequence();
    GpuTimings stamps(gpu, *sequence, device);
    TensorPass detailPass, horizontalPass, selectPass, reducePass, cleanupPass;
    std::array<TensorPass, 6> denoisePasses;
    if (guardSupport) {
        stamps.begin("phasedDetail");
        betweenDispatches(*sequence, {guarded[i], accumulator[i], guardSupport, guardSquares,
                                      support, squaredSupport, rapid.reference, aligned});
        recordPrecision(extendedPrecision, assets::phased_detail, assets::phased_detail_fp32, [&](auto shader, auto asset) {
            using Detail = decltype(shader);
            auto detail = detailPass.useProgram(gpu, *sequence, asset, w, h);
            detail.setVar(Detail::rawHalf, {geometry.rawHalfWidth, geometry.rawHalfHeight});
            detail.setVar(Detail::cfaShift, {geometry.shiftX, geometry.shiftY});
            detail.setVar(Detail::noiseS, sensorS);
            detail.setVar(Detail::noiseO, sensorO);
            detail.bindInputs(Detail::Stable(guarded[i]), Detail::StableMass(guardSupport),
                              Detail::StableSquares(guardSquares), Detail::Mass(support))
                  .writeTo(Detail::Squares(squaredSupport));
        });
        betweenDispatches(*sequence, {squaredSupport, support, guardSupport});
        stamps.begin("phasedHorizontal");
        using Horizontal = shaders::phased_horizontal;
        auto horizontal = horizontalPass.useProgram(gpu, *sequence, assets::phased_horizontal, w, h);
        horizontal.setVar(Horizontal::extent, {int(w), int(h)});
        horizontal.bindInputs(Horizontal::InputStats(squaredSupport)).writeTo(Horizontal::Output(support));
        betweenDispatches(*sequence, {support});
        stamps.begin("phasedSelect");
        recordPrecision(extendedPrecision, assets::phased_select, assets::phased_select_fp32, [&](auto shader, auto asset) {
            using Select = decltype(shader);
            auto select = selectPass.useProgram(gpu, *sequence, asset, w, h);
            select.setVar(Select::extent, {int(w), int(h)});
            select.bindInputs(Select::InputStats(support), Select::LocalStats(squaredSupport),
                              Select::Stable(guarded[i]), Select::Direct(accumulator[i]), Select::Effective(guardSupport))
                  .writeTo(Select::Output(cleanup ? rapid.reference : aligned));
        });
        finalCounts = guardSupport;
    } else {
        stamps.begin("rapidCounts");
        finalCounts = recordRapidCounts(*sequence, reducePass);
    }
    if (cleanup) {
        stamps.begin("motionCleanup");
        auto input = guardSupport ? rapid.reference : accumulator[i];
        // Count reduction and Phased selection have released both RGBA32F
        // support planes. Ping-pong the denoiser without touching the merge.
        betweenDispatches(*sequence, {input, finalCounts, rapid.stencil, aligned, support, squaredSupport});
        using Denoise = shaders::rapid_denoise;
        auto base = input;
        int stride = 1;
        for (auto& stage : denoisePasses) {
            auto dest = base == support ? squaredSupport : support;
            auto denoise = stage.useProgram(gpu, *sequence, assets::rapid_denoise, w, h);
            denoise.setVar(Denoise::rawHalf, {geometry.rawHalfWidth, geometry.rawHalfHeight});
            denoise.setVar(Denoise::cfaShift, {geometry.shiftX, geometry.shiftY});
            denoise.setVar(Denoise::stride, stride);
            denoise.setVar(Denoise::noiseS, sensorS);
            denoise.setVar(Denoise::noiseO, sensorO);
            denoise.bindInputs(Denoise::InputPlane(base), Denoise::Effective(finalCounts),
                               Denoise::Stencil(rapid.stencil)).writeTo(Denoise::Output(dest));
            betweenDispatches(*sequence, {base, dest});
            base = dest;
            stride *= 2;
        }
        using Clean = shaders::motion_cleanup;
        auto pass = cleanupPass.useProgram(gpu, *sequence, assets::motion_cleanup, w, h);
        pass.setVar(Clean::rawHalf, {geometry.rawHalfWidth, geometry.rawHalfHeight});
        pass.setVar(Clean::cfaShift, {geometry.shiftX, geometry.shiftY});
        pass.setVar(Clean::frameCount, float(frames + 1));
        pass.setVar(Clean::resampledFraction, float(resampledFrames) / float(frames));
        pass.bindInputs(Clean::Merged(input), Clean::Effective(finalCounts), Clean::Denoised(base))
            .writeTo(Clean::Output(aligned));
    }
    stamps.endBatch();
    sequence->eval();
    stamps.collect();
    accumulator[i] = aligned;
}

std::vector<float> MergeQueue::effectiveCounts() {
    wait();
    if (!frames || !trackSupport) throw std::logic_error("Missing robust support planes");
    auto sequence = gpu.sequence();
    if (rapid.reference) {
        TensorPass pass;
        auto counts = finalCounts ? finalCounts : recordRapidCounts(*sequence, pass);
        auto result = stageRead<float>(gpu, *sequence, counts);
        sequence->eval();
        return std::vector<float>(result->data(), result->data() + result->size());
    }
    const auto mass = stageRead<float>(gpu, *sequence, support);
    const auto squares = stageRead<float>(gpu, *sequence, squaredSupport);
    sequence->eval();
    std::vector<float> effective(mass->size());
    const auto* m = mass->data();
    const auto* s = squares->data();
    for (size_t i = 0; i < effective.size(); ++i) effective[i] = m[i] * m[i] / s[i];
    return effective;
}

std::vector<std::uint16_t> MergeQueue::normalizedBayer(CaptureTimings* timings,
                                                        std::vector<std::uint16_t> output) {
    const auto latest = readAccumulator(timings);
    if (timings) timings->mark("readback");
    return unpackBayer(geometry, latest->data(), latest->size(), std::move(output));
}
} // namespace photon::esd4d
