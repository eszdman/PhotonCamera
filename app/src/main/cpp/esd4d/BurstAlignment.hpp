//
// Created by eszdman on 21.11.2026.
//

#pragma once

#include "Burst.hpp"
#include <atomic>
#include <future>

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

void startAlignment(BurstState&, AlignmentPreview preview = {});

struct MatchedFrame {
    size_t index;
    BurstFrame frame;
    Warp warp;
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
    // The consumer owns its pixels and may release them after staging the GPU upload.
    std::optional<MatchedFrame> awaitNextFrame();

  private:
    const MotionProvider& motion_;
    std::vector<BurstFrame>& frames_;
    std::vector<std::size_t> order_;
    std::size_t nextPosition_ = 0;
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
    std::atomic<bool> stop_{false};
    std::vector<std::future<Warp>> fields_;
    std::future<void> worker_;
#endif
};

} // namespace photon::esd4d
