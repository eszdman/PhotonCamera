#include "BurstPipeline.hpp"
#include "Alignment.hpp"
#include <utility>

namespace photon::esd4d {

BurstAlignment::BurstAlignment(BurstState& state, std::vector<std::size_t> order)
    : motion_(state.options.motion), frames_(state.frames), order_(std::move(order)) {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    if (!state.useHalide) return;

    std::vector<std::promise<Warp>> slots(order_.size());
    for (auto& slot : slots) fields_.push_back(slot.get_future());
    worker_ = std::async(std::launch::async, [this, &options = state.options, noise = state.result.appliedNoise,
                         reference = std::move(frames_.front().pixels), slots = std::move(slots)]() mutable {
        std::size_t i = 0;
        try {
            noise.s *= options.alignmentNoiseScale;
            noise.o *= options.alignmentNoiseScale;
            const auto start = CaptureTimings::Clock::now();
            PreciseAlignment matcher(options, reference, noise);
            std::vector<std::uint16_t>().swap(reference);
            const auto ready = CaptureTimings::Clock::now();
            CaptureTimings::Duration decodeTime{};
            for (; i < order_.size() && !stop_.load(); ++i) {
                auto& frame = frames_[order_[i]];
                if (!frame.packedRaw10.empty()) {
                    const auto decodeStart = CaptureTimings::Clock::now();
                    frame.decodeRaw10(options.sensor);
                    decodeTime += CaptureTimings::Clock::now() - decodeStart;
                }
                // Publishing the field hands the Bayer frame over to the merge thread.
                slots[i].set_value(matcher.estimate(frame, options, noise));
            }
            if (auto* timings = options.alignmentWorkerTimings) {
                const auto done = CaptureTimings::Clock::now();
                timings->add("referencePyramid", ready - start);
                timings->add("decodeRaw10", decodeTime);
                timings->add("matchFrames", done - ready - decodeTime);
            }
        } catch (...) {
            if (i == slots.size()) throw;
            slots[i].set_exception(std::current_exception());
        }
    });
#endif
}

BurstAlignment::~BurstAlignment() {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    stop_.store(true);
    if (worker_.valid()) worker_.wait();
#endif
}

void BurstAlignment::releaseReferenceForMerge() {
    // An external motion provider can read the reference on every invocation.
    if (!motion_) std::vector<std::uint16_t>().swap(frames_.front().pixels);
}

std::optional<MatchedFrame> BurstAlignment::awaitNextFrame() {
    if (nextPosition_ == order_.size()) return std::nullopt;
    const auto index = order_[nextPosition_];
    auto& frame = frames_[index];
    Warp warp;
    if (motion_) warp = motion_(index, frames_.front(), frame);
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    else if (worker_.valid()) warp = fields_[nextPosition_].get();
#endif
    ++nextPosition_;
    return MatchedFrame{index, std::move(frame), std::move(warp)};
}

} // namespace photon::esd4d
