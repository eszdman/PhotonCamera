//
// Created by eszdman on 21.11.2026.
//

#pragma once

#include "Burst.hpp"
#include <condition_variable>
#include <future>
#include <mutex>

namespace photon::esd4d {

struct BurstState;
using FrameRepair = std::function<void(BurstFrame&, std::size_t)>;

// Use the same history for the reference pyramid and first match. A fixed
// boundary keeps motion independent of which thread wins the race.
struct AlignmentPreview {
    std::vector<std::uint16_t> reference;
    std::vector<std::size_t> sites;
    std::function<void(BurstFrame&)> applyHistory;
    std::future<FrameRepair> repairs;
};

std::vector<std::size_t> mergeOrder(const std::vector<BurstFrame>&);
void startAlignment(BurstState&, AlignmentPreview preview = {});

struct MatchedFrame {
    size_t index;
    BurstFrame frame;
    Warp warp;
    std::size_t position; // Schedule position owns its ring slot until packBayer finishes.
};

// Owns the matcher and its schedule for one burst. The options and frames must
// outlive this object, including while the Halide producer is joining.
class BurstAlignment {
  public:
    BurstAlignment(BurstState&, std::vector<std::size_t> order, AlignmentPreview);
    ~BurstAlignment();
    BurstAlignment(const BurstAlignment&) = delete;
    BurstAlignment& operator=(const BurstAlignment&) = delete;

    void releaseReferenceForMerge();
    // Returns the next frame in exposure order once the matcher has finished reading it.
    // Return its pixels after staging the upload, before requesting the next frame.
    std::optional<MatchedFrame> awaitNextFrame();
    void releasePixels(MatchedFrame&);
    // Only after staging the final alternate. Reuse its storage for readback.
    std::vector<std::uint16_t> takeOutputPlane();

  private:
    const MotionProvider& motion_;
    std::vector<BurstFrame>& frames_;
    std::vector<std::size_t> order_;
    std::size_t nextPosition_ = 0;
    struct Slot {
        // Producer -> matcher -> caller. Only the caller can free a slot again.
        bool inUse = false, recycle = false;
        std::vector<std::uint16_t> plane;
        Warp warp;
    };
    BurstState& state_;
    std::vector<Slot> slots_;
    // Slots impose backpressure, but any returned plane can serve the next slot.
    std::vector<std::vector<std::uint16_t>> freePlanes_;
    std::mutex mutex_;
    std::condition_variable changed_;
    std::size_t loaded_ = 0, matched_ = 0, released_ = 0;
    bool stop_ = false;
    std::exception_ptr error_;
    std::future<void> worker_, prefetch_;
    CaptureTimings::Duration bufferWait_{}, planeTime_{}, decodeTime_{};

    void run(AlignmentPreview preview, FrameRepair repair);
    bool prepare(std::size_t position);
    void stop(std::exception_ptr error = {});
};

} // namespace photon::esd4d
