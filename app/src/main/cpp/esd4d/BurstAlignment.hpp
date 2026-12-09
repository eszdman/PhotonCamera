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
class PreciseAlignment;
class MergeQueue;

struct MatchedFrame {
    size_t index;
    BurstFrame frame;
    Warp warp;
};

// Owns the matcher and its schedule for one burst. The options and frames must
// outlive this object, including while the Halide producer is joining.
class BurstAlignment {
  public:
    // launchBuilderNow starts only the pyramid builder thread (early path);
    // workers always start via startWorkers() with the final noise model.
    BurstAlignment(BurstState&, std::vector<std::size_t> order, bool launchBuilderNow = false);
    void startWorkers(const BurstOptions& options, NoiseModel noise);
    ~BurstAlignment();
    BurstAlignment(const BurstAlignment&) = delete;
    BurstAlignment& operator=(const BurstAlignment&) = delete;

    void releaseReferenceForMerge();
    // Hands workers the merge queue so they pack each frame into its slot
    // right after estimating it (before publishing the warp). Called once
    // by MergeFrames before the consume loop.
    void attachQueue(MergeQueue* queue, float referenceExposure);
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
    std::unique_ptr<PreciseAlignment> matcher_;
    std::shared_ptr<std::vector<std::promise<Warp>>> sharedSlots_;
    std::atomic<bool> builderLaunched_{false};
    bool workersLaunched_ = false;
    void launchBuilder(const BurstOptions& options, NoiseModel noise);
    std::thread builder_;
    std::mutex readyMutex_;
    std::condition_variable readyCv_;
    bool matcherReady_ = false;
    std::exception_ptr buildError_;
    std::vector<std::thread> workers_;
    MergeQueue* queue_ = nullptr;
    float referenceExposure_ = 1;
    std::mutex queueMutex_;
    std::condition_variable queueCv_;
    bool queueReady_ = false;
    std::atomic<size_t> nextClaim_{0};
    std::atomic<int64_t> decodeNanos_{0};
    std::atomic<int64_t> matchNanos_{0};
    int64_t pyramidNanos_ = 0;
    CaptureTimings* alignmentTimings_ = nullptr;
#endif
};

} // namespace photon::esd4d
