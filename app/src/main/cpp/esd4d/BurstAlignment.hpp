//
// Created by eszdman on 21.11.2026.
//

#pragma once

#include "Burst.hpp"
#ifdef ESD4D_HAS_PRECISE_ALIGNMENT
#include <atomic>
#include <condition_variable>
#include <exception>
#include <future>
#include <mutex>
#include <thread>
#endif

namespace photon::esd4d {

struct BurstState;

struct MatchedFrame {
    size_t index;
    BurstFrame frame;
    Warp warp;
};

// Owns the matcher and its schedule for one burst. The options and frames must
// outlive this object, including while the Halide producer is joining.
class BurstAlignment {
  public:
    BurstAlignment(BurstState&, std::vector<std::size_t> order);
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
    // Decode pipeline: the decoder thread unpacks raw10 alternates ahead of
    // the matcher, bounded to a small window of decoded-but-unmatched frames.
    std::thread decoder_;
    std::mutex gateMutex_;
    std::condition_variable gateCv_;
    size_t decodeReady_ = 0;
    size_t matchDone_ = 0;
    std::exception_ptr decodeError_;
    std::atomic<int64_t> decodeNanos_{0};
#endif
};

} // namespace photon::esd4d
