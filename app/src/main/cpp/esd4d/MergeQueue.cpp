//
// Created by eszdman on 22.11.2026.
//

#include "MergeQueue.hpp"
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
    auto staging = gpu.tensorT<T>(image->memorySize() / sizeof(T), host);
    sequence.record(std::make_shared<StagedImageCopy>(image, staging, StagedImageCopy::download));
    return staging;
}

void betweenDispatches(kp::Sequence& sequence, const Objects& images) {
    sequence.record<kp::OpMemoryBarrier>(images, shaderAccess, shaderAccess, Stage::eComputeShader, Stage::eComputeShader);
}
} // namespace

MergeQueue::MergeQueue(gpu::ComputeContext& context, Geometry g, const PackedQuads& base,
                       const PackedQuads& kernels, CombineMode mode, bool trackDenoiseSupport)
    : gpu(context.device()), geometry(g), packedWords(base.size()),
      trackSupport(mode == CombineMode::robust && trackDenoiseSupport) {
    const bool coverage = mode == CombineMode::coverage;
    checkMergeLimits(context, g, coverage);
    const auto w = unsigned(g.rawHalfWidth + g.shiftX), h = unsigned(g.rawHalfHeight + g.shiftY);
    if (base.size() != std::uint64_t(w) * h * 2 ||
        kernels.size() != std::uint64_t(g.kernelWidth) * g.kernelHeight * 2)
        throw std::invalid_argument("Packed quad buffer size mismatch");
    for (auto& acc : accumulator) acc = gpu.halfImage(w, h, 4);
    aligned = gpu.halfImage(w, h, 4);
    kernelMap = gpu.halfImage(g.kernelWidth, g.kernelHeight, 4);
    // Unused shader ports still get valid, format-matched descriptors.
    alignedCoverage = gpu.halfImage(coverage ? w : 1, coverage ? h : 1, 4);
    laneSupport = gpu.postImage(coverage ? w : 1, coverage ? h : 1, 4, Type::eFloat);
    const bool robust = mode != CombineMode::scheduled;
    support = gpu.postImage(robust ? w : 1, robust ? h : 1, 1, Type::eFloat);
    squaredSupport = gpu.postImage(trackSupport ? w : 1, trackSupport ? h : 1, 1, Type::eFloat);
    auto sequence = gpu.sequence();
    // Initialize writable layouts before the first dispatch. OpAlgoDispatch's
    // default transfer-to-compute barrier covers shader reads, not first writes.
    sequence->record<kp::OpMemoryBarrier>(Objects{accumulator[1], aligned, alignedCoverage, support, laneSupport, squaredSupport},
        Access{}, shaderAccess, Stage::eTopOfPipe, Stage::eComputeShader);
    sequence->record(std::make_shared<StagedImageCopy>(accumulator[0], gpu.tensorT(base, host), StagedImageCopy::upload));
    sequence->record(std::make_shared<StagedImageCopy>(kernelMap, gpu.tensorT(kernels, host), StagedImageCopy::upload));
    sequence->eval();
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
        if (!sourceFrame) sourceFrame = gpu.halfImage(aligned->getX(), aligned->getY(), 4);
    }
    // Unwarped replay uploads directly into the image consumed by combine.
    auto input = warp ? sourceFrame : aligned;
    sequence.record(std::make_shared<StagedImageCopy>(input, slot.upload, StagedImageCopy::upload));
    if (frames) betweenDispatches(sequence, {accumulator[0], accumulator[1], aligned, alignedCoverage,
                                              support, laneSupport, squaredSupport});
    return input;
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
    auto& count = exposure >= 0.95f ? longCount : shortCount;
    return {gpu, geometry, std::move(sequence), std::move(stamps), slot.warpPass, slot.combinePass,
            input, accumulator[current], accumulator[1 - current], aligned, kernelMap, slot.motion, support,
            alignedCoverage, laneSupport, squaredSupport, trackSupport, frames + 1, count};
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
    auto staging = stageRead<uint32_t>(gpu, *sequence, accumulator[frames % accumulator.size()]);
    sequence->eval();
    return staging;
}

std::array<PackedStaging, 3> MergeQueue::inspect(const Recording& frame) {
    wait();
    auto sequence = gpu.sequence();
    std::array<PackedStaging, 3> staging{stageRead<uint32_t>(gpu, *sequence, frame.previous),
                                        stageRead<uint32_t>(gpu, *sequence, frame.aligned),
                                        stageRead<uint32_t>(gpu, *sequence, frame.next)};
    sequence->eval();
    return staging;
}

std::vector<float> MergeQueue::effectiveCounts() {
    wait();
    if (!frames || !trackSupport) throw std::logic_error("Missing robust support planes");
    auto sequence = gpu.sequence();
    const auto mass = stageRead<float>(gpu, *sequence, support);
    const auto squares = stageRead<float>(gpu, *sequence, squaredSupport);
    sequence->eval();
    std::vector<float> effective(mass->size());
    const auto* m = mass->data();
    const auto* s = squares->data();
    for (size_t i = 0; i < effective.size(); ++i) effective[i] = m[i] * m[i] / s[i];
    return effective;
}

std::vector<std::uint16_t> MergeQueue::normalizedBayer(CaptureTimings* timings) {
    const auto latest = readAccumulator(timings);
    if (timings) timings->mark("readback");
    return unpackBayer(geometry, latest->data(), latest->size());
}
} // namespace photon::esd4d
