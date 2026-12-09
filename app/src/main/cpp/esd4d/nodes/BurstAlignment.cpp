#include "BurstPipeline.hpp"
#include "Alignment.hpp"
#include "esd4d/MergeQueue.hpp"
#include "normalizeRaw.hpp"
#include <chrono>
#include <utility>

namespace photon::esd4d {

BurstAlignment::BurstAlignment(BurstState& state, std::vector<std::size_t> order, bool launchBuilderNow)
    : motion_(state.options.motion), frames_(state.frames), order_(std::move(order)) {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    if (!state.useHalide) return;

    std::vector<std::promise<Warp>> slots(order_.size());
    for (auto& slot : slots) fields_.push_back(slot.get_future());
    sharedSlots_ = std::make_shared<std::vector<std::promise<Warp>>>(std::move(slots));
    alignmentTimings_ = state.options.alignmentWorkerTimings;
    if (launchBuilderNow) launchBuilder(state.options, state.result.appliedNoise);
#endif
}

#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
void BurstAlignment::launchBuilder(const BurstOptions& options, NoiseModel noise) {
    if (builderLaunched_.exchange(true)) return;
    noise.s *= options.alignmentNoiseScale;
    noise.o *= options.alignmentNoiseScale;
    // Build the shared matcher (reference pyramid) on a builder thread so it
    // overlaps later main-thread stages instead of blocking construction;
    // workers decode their claimed frame first, then wait for the matcher
    // before estimating. Building on one thread also initializes the Halide
    // runtime serially before any concurrent estimate() calls. The reference
    // copy is taken here, before releaseReferenceForMerge can clear it.
    builder_ = std::thread([this, &options, noise, reference = frames_.front().pixels]() mutable {
        const auto buildStart = CaptureTimings::Clock::now();
        try {
            matcher_ = std::make_unique<PreciseAlignment>(options, reference, noise);
        } catch (...) {
            std::lock_guard lock(readyMutex_);
            buildError_ = std::current_exception();
        }
        pyramidNanos_ = std::chrono::duration_cast<std::chrono::nanoseconds>(
            CaptureTimings::Clock::now() - buildStart).count();
        {
            std::lock_guard lock(readyMutex_);
            matcherReady_ = true;
        }
        readyCv_.notify_all();
    });
}
#endif

void BurstAlignment::startWorkers(const BurstOptions& options, NoiseModel noise) {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    if (workersLaunched_ || !sharedSlots_) return;
    workersLaunched_ = true;
    launchBuilder(options, noise);
    noise.s *= options.alignmentNoiseScale;
    noise.o *= options.alignmentNoiseScale;

    // Matching is per-frame independent given the reference, and the AOT
    // alignburst schedules make no parallel-runtime calls, so run a small
    // worker pool: each worker decodes its claimed frame and estimates it.
    // refineNet's shared network object is not assumed reentrant, so that
    // configuration stays serial.
    const size_t workerCount = options.tunables.refineNet ? 1 : 4;
    for (size_t w = 0; w < workerCount; ++w) {
        workers_.emplace_back([this, &options, noise, sharedSlots = sharedSlots_]() {
            // Workers already parallelize across frames; row-parallel decode
            // inside each worker would oversubscribe the cores.
            normalizeRowThreads() = 1;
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
                    {
                        std::unique_lock lock(readyMutex_);
                        readyCv_.wait(lock, [&] { return matcherReady_ || stop_.load(); });
                        if (buildError_ || !matcher_) break;
                    }
                    Warp warp = matcher_->estimate(frame, options, noise);
                    matchNanos_ += std::chrono::duration_cast<std::chrono::nanoseconds>(
                        CaptureTimings::Clock::now() - start).count();
                    {
                        std::unique_lock lock(queueMutex_);
                        queueCv_.wait(lock, [&] { return queueReady_ || stop_.load(); });
                        if (queueReady_) queue_->packAlternate(i, options.sensor, frame, referenceExposure_);
                    }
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
#else
    (void)options;
    (void)noise;
#endif
}

void BurstAlignment::attachQueue(MergeQueue* queue, float referenceExposure) {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    {
        std::lock_guard lock(queueMutex_);
        queue_ = queue;
        referenceExposure_ = referenceExposure;
        queueReady_ = true;
    }
    queueCv_.notify_all();
#else
    (void)queue;
    (void)referenceExposure;
#endif
}

BurstAlignment::~BurstAlignment() {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    stop_.store(true);
    queueCv_.notify_all();
    readyCv_.notify_all();
    if (builder_.joinable()) builder_.join();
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
