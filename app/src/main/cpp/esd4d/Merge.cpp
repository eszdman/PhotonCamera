#include "framework/esd4d/MergeQueue.hpp"
#include <stdexcept>

namespace photon::esd4d {

struct RobustMerge::Replay {
    std::shared_ptr<ComputeContext> context;
    CombineMode mode;
    MergeQueue queue;

    Replay(std::shared_ptr<ComputeContext> ctx, Geometry g, const PackedQuads& base, const PackedQuads& kernels,
           CombineMode selected, bool mappedInput)
        : context(std::move(ctx)), mode(selected),
          queue(*context, g, base, kernels, mode, mappedInput) {}
};

RobustMerge::RobustMerge(Geometry geometry, const PackedQuads& reference, const PackedQuads& kernelMap, bool robust)
    : RobustMerge(std::make_shared<ComputeContext>(), geometry, reference, kernelMap, robust) {}

RobustMerge::RobustMerge(std::shared_ptr<ComputeContext> context, Geometry geometry, const PackedQuads& reference,
                         const PackedQuads& kernelMap, bool robust, bool mappedInput, bool coverage) {
    if (!context) throw std::invalid_argument("Missing compute context");
    replay_ = std::make_unique<Replay>(std::move(context), geometry, reference, kernelMap,
                                       combineMode(robust, coverage), mappedInput);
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

PackedQuads RobustMerge::result() const { return replay_->queue.readAccumulator().vector(); }

std::vector<std::uint16_t> RobustMerge::normalizedBayer(CaptureTimings* timings) const {
    return replay_->queue.normalizedBayer(timings);
}

} // namespace photon::esd4d
