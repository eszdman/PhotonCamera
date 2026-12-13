#include "BurstPipeline.hpp"
#include "Alignment.hpp"
#include <utility>

namespace photon::esd4d {

#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
namespace {
// Neither the detector nor the merge may see provisional repairs. Reuse the
// private RAW10 decode for the merge by restoring just the touched samples.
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
    first.useDecodedRaw10(std::move(decoded));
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
    : motion_(state.options.motion), frames_(state.frames), order_(std::move(order)) {
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    if (!state.useHalide) return;

    std::vector<std::promise<Warp>> slots(order_.size());
    for (auto& slot : slots) fields_.push_back(slot.get_future());
    if (!preview.repairs.valid()) preview.reference = std::move(frames_.front().pixels);
    worker_ = std::async(std::launch::async, [this, &options = state.options, noise = state.result.appliedNoise,
                         repair = std::move(state.repairFrame), preview = std::move(preview),
                         slots = std::move(slots)]() mutable {
        std::size_t i = 0;
        try {
            noise.s *= options.alignmentNoiseScale;
            noise.o *= options.alignmentNoiseScale;
            const auto start = CaptureTimings::Clock::now();
            PreciseAlignment matcher(options, preview.reference, noise);
            std::vector<std::uint16_t>().swap(preview.reference);
            const auto ready = CaptureTimings::Clock::now();
            CaptureTimings::Duration decodeTime{}, repairWait{};
            const bool overlap = preview.repairs.valid();
            for (; i < order_.size() && !stop_.load(); ++i) {
                auto& frame = frames_[order_[i]];
                auto decodeStart = CaptureTimings::Clock::now();
                // Unpack into private storage. The verifier may still be reading
                // the original packed bytes or normalized plane until get().
                std::vector<std::uint16_t> decoded;
                if (!frame.packedRaw10.empty()) decoded = frame.unpackRaw10(options.sensor);
                std::optional<Warp> early;
                if (preview.repairs.valid()) {
                    decodeTime += CaptureTimings::Clock::now() - decodeStart;
                    early = matchPreview(matcher, options, noise, preview, frame, decoded);
                    const auto waitStart = CaptureTimings::Clock::now();
                    repair = preview.repairs.get();
                    decodeStart = CaptureTimings::Clock::now();
                    repairWait = decodeStart - waitStart;
                    preview = {};
                }
                if (!decoded.empty()) frame.useDecodedRaw10(std::move(decoded));
                if (repair) repair(frame, order_[i]);
                decodeTime += CaptureTimings::Clock::now() - decodeStart;
                // Publishing the field hands the Bayer frame over to the merge thread.
                slots[i].set_value(early ? std::move(*early) : matcher.estimate(frame, options, noise));
            }
            if (auto* timings = options.alignmentWorkerTimings) {
                const auto done = CaptureTimings::Clock::now();
                timings->add("referencePyramid", ready - start);
                if (overlap) timings->add("hotPixelWait", repairWait);
                timings->add("decodeRaw10", decodeTime);
                timings->add("matchFrames", done - ready - decodeTime - repairWait);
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
