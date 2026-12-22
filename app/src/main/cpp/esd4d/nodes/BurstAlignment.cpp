#include "BurstPipeline.hpp"
#include "Alignment.hpp"
#include <algorithm>
#include <utility>

namespace photon::esd4d {

#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
namespace {
// Neither the detector nor the merge may see provisional repairs. Reuse the
// private RAW decode for the merge by restoring just the touched samples.
Warp matchPreview(const PreciseAlignment& matcher, const BurstOptions& options, NoiseModel noise,
                  const AlignmentPreview& preview, const BurstFrame& frame, std::vector<std::uint16_t>& decoded) {
    if (decoded.empty()) {
        auto copy = frame;
        preview.applyHistory(copy);
        return matcher.estimate(copy, options, noise);
    }
    BurstFrame first;
    first.layerMultiplier = frame.layerMultiplier;
    first.exposureNs = frame.exposureNs;
    first.homography = frame.homography;
    first.useDecodedRaw(std::move(decoded));
    std::vector<std::uint16_t> original;
    original.reserve(preview.sites.size());
    for (auto site : preview.sites) original.push_back(first.pixels[site]);
    preview.applyHistory(first);
    auto warp = matcher.estimate(first, options, noise);
    decoded = std::move(first.pixels);
    for (size_t j = 0; j < original.size(); ++j) decoded[preview.sites[j]] = original[j];
    return warp;
}
} // namespace
#endif

BurstAlignment::BurstAlignment(BurstState& state, std::vector<std::size_t> order, AlignmentPreview preview)
    : motion_(state.options.motion), frames_(state.frames), order_(std::move(order)), state_(state) {
    if (order_.empty() || !state.streamAlternates) return;
    slots_.resize(std::min(order_.size(), std::size_t(std::clamp(state.options.tunables.frameBuffers, 2, 4))));
    freePlanes_.reserve(slots_.size());
    if (!preview.repairs.valid() && !motion_) preview.reference = std::move(frames_.front().pixels);
    worker_ = std::async(std::launch::async, [this, preview = std::move(preview),
                                             repair = std::move(state.repairFrame)]() mutable {
        try {
            run(std::move(preview), std::move(repair));
        } catch (...) {
            stop(std::current_exception());
        }
    });
}

void BurstAlignment::stop(std::exception_ptr error) {
    {
        std::lock_guard lock(mutex_);
        if (error && !error_) error_ = error;
        stop_ = true;
    }
    changed_.notify_all();
}

BurstAlignment::~BurstAlignment() {
    // Wake both sides on e.g. a rejected motion field or a failed Vulkan submission.
    stop();
    if (worker_.valid()) worker_.wait();
    if (prefetch_.valid()) prefetch_.wait();
}

// Exactly one producer, either the matcher itself or its optional CRAW prefetcher.
bool BurstAlignment::prepare(std::size_t position) {
    using Clock = CaptureTimings::Clock;
    auto& slot = slots_[position % slots_.size()];
    const auto index = order_[position];
    auto& frame = frames_[index];
    const bool cached = state_.loader && !frame.pixels.empty();
    const auto start = Clock::now();
    {
        std::unique_lock lock(mutex_);
        changed_.wait(lock, [&] { return stop_ || !slot.inUse; });
        if (stop_) return false;
        slot.inUse = true;
        slot.recycle = state_.loader || frame.hasPacked();
        if (slot.recycle && !cached && !freePlanes_.empty()) {
            slot.plane.swap(freePlanes_.back());
            freePlanes_.pop_back();
        }
    }
    const auto acquired = Clock::now();
    bufferWait_ += acquired - start;
    if (!slot.recycle) return true;
    if (cached) {
        // Already normalized by the detector; repair is still pending.
        slot.plane.swap(frame.pixels);
        return true;
    }
    const auto& sensor = state_.options.sensor;
    if (slot.plane.empty()) slot.plane.resize(std::size_t(sensor.width) * sensor.height);
    const auto decode = Clock::now();
    planeTime_ += decode - acquired;
    if (state_.loader) state_.loadNormalized(index, slot.plane);
    else slot.plane = frame.unpackRaw(sensor, std::move(slot.plane));
    decodeTime_ += Clock::now() - decode;
    return true;
}

void BurstAlignment::run(AlignmentPreview preview, FrameRepair repair) {
    using Clock = CaptureTimings::Clock;
    const auto& options = state_.options;
    const auto start = Clock::now();
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    auto noise = state_.result.appliedNoise;
    noise.s *= options.alignmentNoiseScale;
    noise.o *= options.alignmentNoiseScale;
    std::optional<PreciseAlignment> matcher;
    if (state_.useHalide) matcher.emplace(options, preview.reference, noise);
#endif
    const auto pyramid = Clock::now();
    // Don't first-touch several sensor-sized buffers alongside Vulkan image
    // allocation. The pyramid's input can feed the first decode immediately.
    if (!preview.reference.empty() && state_.result.frameCacheHits < slots_.size())
        freePlanes_.push_back(std::move(preview.reference));
    else std::vector<std::uint16_t>().swap(preview.reference);
    const bool prefetch = state_.loader && state_.useHalide && options.tunables.prefetchCraw;
    if (prefetch) {
        prefetch_ = std::async(std::launch::async, [this] {
            try {
                for (std::size_t i = 0; i < order_.size(); ++i) {
                    if (!prepare(i)) return;
                    {
                        std::lock_guard lock(mutex_);
                        ++loaded_;
                    }
                    changed_.notify_all();
                }
            } catch (...) {
                stop(std::current_exception());
            }
        });
    }
    CaptureTimings::Duration loadWait{}, matchTime{}, repairTime{}, repairWait{};
    for (std::size_t i = 0; i < order_.size(); ++i) {
        if (prefetch) {
            const auto wait = Clock::now();
            std::unique_lock lock(mutex_);
            changed_.wait(lock, [&] { return stop_ || loaded_ > i; });
            if (stop_) return;
            loadWait += Clock::now() - wait;
        } else if (!prepare(i)) return;
        const auto index = order_[i];
        auto& frame = frames_[index];
        auto& slot = slots_[i % slots_.size()];
        std::optional<Warp> early;
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
        if (preview.repairs.valid()) {
            const auto before = Clock::now();
            // An unpacked alternate must never see stale data from a packed slot.
            std::vector<std::uint16_t> empty;
            early = matchPreview(*matcher, options, noise, preview, frame, slot.recycle ? slot.plane : empty);
            const auto wait = Clock::now();
            matchTime += wait - before;
            repair = preview.repairs.get();
            repairWait += Clock::now() - wait;
            preview = {};
        }
#endif
        if (slot.recycle) frame.useDecodedRaw(std::move(slot.plane));
        const auto before = Clock::now();
        if (repair) repair(frame, index);
        const auto match = Clock::now();
        repairTime += match - before;
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
        if (matcher) slot.warp = early ? std::move(*early) : matcher->estimate(frame, options, noise);
#endif
        matchTime += Clock::now() - match;
        {
            std::lock_guard lock(mutex_);
            ++matched_;
        }
        changed_.notify_all();
    }
    if (auto* timings = options.alignmentWorkerTimings) {
        timings->add("referencePyramid", pyramid - start);
        timings->add("prepareRawPlane", planeTime_);
        timings->add("decodeRaw", decodeTime_);
        timings->add("decodeBufferWait", bufferWait_);
        if (prefetch) timings->add("frameLoadWait", loadWait);
        if (repairWait.count()) timings->add("hotPixelWait", repairWait);
        timings->add("repairRaw", repairTime);
        timings->add("matchFrames", matchTime);
    }
}

void BurstAlignment::releasePixels(MatchedFrame& matched) {
    if (!slots_.empty()) {
        auto& slot = slots_[matched.position % slots_.size()];
        {
            std::lock_guard lock(mutex_);
            if (slot.recycle) freePlanes_.push_back(std::move(matched.frame.pixels));
            slot.inUse = false;
            ++released_;
        }
        changed_.notify_all();
    }
    std::vector<std::uint16_t>().swap(matched.frame.pixels);
}

std::vector<std::uint16_t> BurstAlignment::takeOutputPlane() {
    // All checkouts have completed; no producer can touch the free list now.
    if (released_ != order_.size() || freePlanes_.empty()) return {};
    auto output = std::move(freePlanes_.back());
    freePlanes_.clear();
    return output;
}

void BurstAlignment::releaseReferenceForMerge() {
    if (!motion_) std::vector<std::uint16_t>().swap(frames_.front().pixels);
}

std::optional<MatchedFrame> BurstAlignment::awaitNextFrame() {
    if (state_.options.progress) state_.options.progress(nextPosition_ + 1, frames_.size());
    if (nextPosition_ == order_.size()) return std::nullopt;
    const auto index = order_[nextPosition_];
    auto& frame = frames_[index];
    Warp warp;
    if (!slots_.empty()) {
        std::unique_lock lock(mutex_);
        changed_.wait(lock, [&] { return error_ || matched_ > nextPosition_; });
        if (error_) std::rethrow_exception(error_);
        // With no matcher, keep a fresh identity field even after a ring wrap.
        if (state_.useHalide) warp = std::move(slots_[nextPosition_ % slots_.size()].warp);
    }
    if (motion_) warp = motion_(index, frames_.front(), frame);
    return MatchedFrame{index, std::move(frame), std::move(warp), nextPosition_++};
}

} // namespace photon::esd4d
