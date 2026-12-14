#include "esd4d/MergeQueue.hpp"
#include <stdexcept>

namespace photon::esd4d {

void checkMergeLimits(const gpu::ComputeContext& context, const Geometry& g, bool perLaneSupport) {
    if (g.rawHalfWidth <= 0 || g.rawHalfHeight <= 0 || g.kernelWidth <= 0 || g.kernelHeight <= 0 ||
        g.shiftX < 0 || g.shiftX > 1 || g.shiftY < 0 || g.shiftY > 1)
        throw std::invalid_argument("Invalid packed Bayer geometry");
    const auto limits = context.device().getDeviceProperties().limits;
    const auto width = std::uint64_t(g.rawHalfWidth) + g.shiftX;
    const auto height = std::uint64_t(g.rawHalfHeight) + g.shiftY;
    // RGBA16F, RGBA32F and R32F are core Vulkan sampled/storage formats in
    // optimal tiling; no filtering or extended storage-image format feature is used.
    // Kompute also represents byte counts for images and staging tensors in 32 bits.
    const auto dim = limits.maxImageDimension2D;
    if (width > dim || height > dim || uint32_t(g.kernelWidth) > dim || uint32_t(g.kernelHeight) > dim ||
        width * height > INT32_MAX / (perLaneSupport ? 16u : 8u) ||
        std::uint64_t(g.kernelWidth) * g.kernelHeight > INT32_MAX / 8u)
        throw std::length_error("Bayer or kernel plane exceeds Vulkan image/staging extent");
    if ((width + 7) / 8 > limits.maxComputeWorkGroupCount[0] ||
        (height + 7) / 8 > limits.maxComputeWorkGroupCount[1] ||
        limits.maxPerStageDescriptorStorageImages < 8 || limits.maxDescriptorSetStorageImages < 8 ||
        limits.maxPerStageDescriptorSampledImages < 6 || limits.maxDescriptorSetSampledImages < 6 ||
        limits.maxPerStageDescriptorSamplers < 6 || limits.maxDescriptorSetSamplers < 6 ||
        limits.maxPerStageResources < 9)
        throw std::runtime_error("Merge dispatch exceeds Vulkan device limits");
}

struct RobustMerge::Replay {
    std::shared_ptr<gpu::ComputeContext> context;
    CombineMode mode;
    MergeQueue queue;

    Replay(std::shared_ptr<gpu::ComputeContext> ctx, Geometry g, const PackedQuads& base, const PackedQuads& kernels,
           CombineMode selected)
        : context(std::move(ctx)), mode(selected),
          queue(*context, g, base, kernels, mode) {}
};

RobustMerge::RobustMerge(Geometry geometry, const PackedQuads& reference, const PackedQuads& kernelMap, bool robust)
    : RobustMerge(std::make_shared<gpu::ComputeContext>(), geometry, reference, kernelMap, robust) {}

RobustMerge::RobustMerge(std::shared_ptr<gpu::ComputeContext> context, Geometry geometry, const PackedQuads& reference,
                         const PackedQuads& kernelMap, bool robust, bool /*legacyMappedInput*/, bool coverage) {
    if (!context) throw std::invalid_argument("Missing compute context");
    replay_ = std::make_unique<Replay>(std::move(context), geometry, reference, kernelMap,
                                       combineMode(robust, coverage));
}
RobustMerge::~RobustMerge() = default;

void RobustMerge::addAligned(const PackedQuads& frame, float noiseS, float noiseO, float exposure) {
    replay_->queue.stagePacked(frame);
    if (replay_->mode == CombineMode::coverage) {
        Warp identity;
        mergeStagedFrame(replay_->queue, replay_->mode, &identity, noiseS, noiseO, exposure);
    } else {
        mergeStagedFrame(replay_->queue, replay_->mode, nullptr, noiseS, noiseO, exposure);
    }
    replay_->queue.wait();
}

void RobustMerge::addFrame(const PackedQuads& frame, const Warp& warp, float noiseS, float noiseO, float exposure) {
    submitFrame(frame, warp, noiseS, noiseO, exposure);
    replay_->queue.wait();
}

void RobustMerge::submitFrame(const PackedQuads& frame, const Warp& warp, float noiseS, float noiseO, float exposure) {
    replay_->queue.stagePacked(frame);
    mergeStagedFrame(replay_->queue, replay_->mode, &warp, noiseS, noiseO, exposure);
}

void RobustMerge::submitBayer(const Sensor& sensor, const std::vector<std::uint16_t>& pixels, SampleFormat format,
                              float referenceExposure, const Warp& warp, float noiseS, float noiseO,
                              float exposure, CaptureTimings* timings, CaptureTimings* gpuTimings) {
    replay_->queue.packBayer(sensor, pixels, format, referenceExposure, timings);
    mergeStagedFrame(replay_->queue, replay_->mode, &warp, noiseS, noiseO, exposure, gpuTimings);
    if (timings) timings->mark("recordAndSubmit");
}

PackedQuads RobustMerge::result() const { return replay_->queue.readAccumulator()->vector(); }

std::vector<std::uint16_t> RobustMerge::normalizedBayer(CaptureTimings* timings) const {
    return replay_->queue.normalizedBayer(timings);
}

} // namespace photon::esd4d
