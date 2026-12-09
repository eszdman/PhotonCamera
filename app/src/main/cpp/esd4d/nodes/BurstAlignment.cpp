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

    // Decode alternates on their own thread, at most a small window ahead of
    // the matcher, so scalar raw10 unpacking overlaps Halide matching (and
    // the reference pyramid build) instead of serializing with it. Frames are
    // still decoded, matched, and merged in the same order with the same
    // kernels; only the scheduling changes.
    constexpr size_t decodeWindow = 2;
    decoder_ = std::thread([this, &options = state.options]() {
        try {
            for (size_t i = 0; i < order_.size(); ++i) {
                {
                    std::unique_lock lock(gateMutex_);
                    gateCv_.wait(lock, [&] { return i < matchDone_ + decodeWindow || stop_.load(); });
                    if (stop_.load()) return;
                }
                auto& frame = frames_[order_[i]];
                if (!frame.packedRaw10.empty()) {
                    const auto start = CaptureTimings::Clock::now();
                    frame.decodeRaw10(options.sensor);
                    decodeNanos_ += std::chrono::duration_cast<std::chrono::nanoseconds>(
                        CaptureTimings::Clock::now() - start).count();
                }
                {
                    std::lock_guard lock(gateMutex_);
                    decodeReady_ = i + 1;
                }
                gateCv_.notify_all();
            }
        } catch (...) {
            {
                std::lock_guard lock(gateMutex_);
                decodeError_ = std::current_exception();
            }
            gateCv_.notify_all();
        }
    });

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
            CaptureTimings::Duration matchTime{};
            for (; i < order_.size() && !stop_.load(); ++i) {
                {
                    std::unique_lock lock(gateMutex_);
                    gateCv_.wait(lock, [&] {
                        return decodeReady_ > i || stop_.load() || decodeError_ != nullptr;
                    });
                    if (decodeError_) std::rethrow_exception(decodeError_);
                    if (stop_.load()) break;
                }
                auto& frame = frames_[order_[i]];
                const auto matchStart = CaptureTimings::Clock::now();
                // Publishing the field hands the Bayer frame over to the merge thread.
                slots[i].set_value(matcher.estimate(frame, options, noise));
                matchTime += CaptureTimings::Clock::now() - matchStart;
                {
                    std::lock_guard lock(gateMutex_);
                    matchDone_ = i + 1;
                }
                gateCv_.notify_all();
            }
            if (auto* timings = options.alignmentWorkerTimings) {
                const auto done = CaptureTimings::Clock::now();
                timings->add("referencePyramid", ready - start);
                timings->add("decodeRaw10",
                             CaptureTimings::Duration(decodeNanos_.load()));
                timings->add("matchFrames", matchTime);
                (void)done;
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
    gateCv_.notify_all();
    if (worker_.valid()) worker_.wait();
    if (decoder_.joinable()) decoder_.join();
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
