#include "BurstPipeline.hpp"
#include "Alignment.hpp"
#include <chrono>
#include <utility>

namespace photon::esd4d {

BurstAlignment::BurstAlignment(BurstState& state, std::vector<std::size_t> order)
    : motion_(state.options.motion), frames_(state.frames), order_(std::move(order)) {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    if (!state.useHalide) return;

    std::vector<std::promise<Warp>> slots(order_.size());
    for (auto& slot : slots) fields_.push_back(slot.get_future());

    const auto& options = state.options;
    auto noise = state.result.appliedNoise;
    noise.s *= options.alignmentNoiseScale;
    noise.o *= options.alignmentNoiseScale;
    alignmentTimings_ = options.alignmentWorkerTimings;
    const auto buildStart = CaptureTimings::Clock::now();
    // One shared matcher: the reference pyramid is built once here (which
    // also initializes the Halide runtime serially) and estimate() only
    // reads it, so workers can match concurrently.
    matcher_ = std::make_unique<PreciseAlignment>(options, frames_.front().pixels, noise);
    pyramidNanos_ = std::chrono::duration_cast<std::chrono::nanoseconds>(
        CaptureTimings::Clock::now() - buildStart).count();

    // Matching is per-frame independent given the reference, and the AOT
    // alignburst schedules make no parallel-runtime calls, so run a small
    // worker pool: each worker decodes its claimed frame and estimates it.
    // refineNet's shared network object is not assumed reentrant, so that
    // configuration stays serial.
    const size_t workerCount = options.tunables.refineNet ? 1 : 4;
    auto sharedSlots = std::make_shared<std::vector<std::promise<Warp>>>(std::move(slots));
    for (size_t w = 0; w < workerCount; ++w) {
        workers_.emplace_back([this, &options, noise, sharedSlots]() {
            auto& slots = *sharedSlots;
            while (!stop_.load()) {
                const size_t i = nextClaim_.fetch_add(1);
                if (i >= order_.size()) break;
                auto& frame = frames_[order_[i]];
                bool published = false;
                try {
                    if (frame.hasPacked()) {
                        const auto start = CaptureTimings::Clock::now();
                        frame.decodeRaw10(options.sensor);
                        decodeNanos_ += std::chrono::duration_cast<std::chrono::nanoseconds>(
                            CaptureTimings::Clock::now() - start).count();
                    }
                    const auto start = CaptureTimings::Clock::now();
                    Warp warp = matcher_->estimate(frame, options, noise);
                    matchNanos_ += std::chrono::duration_cast<std::chrono::nanoseconds>(
                        CaptureTimings::Clock::now() - start).count();
                    slots[i].set_value(std::move(warp));
                    published = true;
                } catch (...) {
                    if (!published) {
                        try {
                            slots[i].set_exception(std::current_exception());
                        } catch (...) {
                        }
                    }
                    stop_.store(true);
                    break;
                }
            }
        });
    }
#endif
}

BurstAlignment::~BurstAlignment() {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    stop_.store(true);
    for (auto& worker : workers_) {
        if (worker.joinable()) worker.join();
    }
    if (alignmentTimings_) {
        alignmentTimings_->add("referencePyramid", CaptureTimings::Duration(pyramidNanos_));
        alignmentTimings_->add("decodeRaw10", CaptureTimings::Duration(decodeNanos_.load()));
        alignmentTimings_->add("matchFrames", CaptureTimings::Duration(matchNanos_.load()));
    }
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
    else if (!workers_.empty()) warp = fields_[nextPosition_].get();
#endif
    ++nextPosition_;
    return MatchedFrame{index, std::move(frame), std::move(warp)};
}

} // namespace photon::esd4d
