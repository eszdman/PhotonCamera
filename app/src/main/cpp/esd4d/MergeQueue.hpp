#pragma once

#include "esd4d/Merge.hpp"
#include "Shader.hpp"
#include "framework/kompute/ComputeContext.hpp"
#include "framework/kompute/GpuTimings.hpp"

namespace photon::esd4d {

enum class CombineMode { robust, scheduled, coverage, rapid, phased };
inline bool supportsCounts(CombineMode mode) {
    return mode == CombineMode::robust || mode == CombineMode::rapid || mode == CombineMode::phased;
}
inline CombineMode combineMode(bool robust, bool coverage) {
    if (coverage) return CombineMode::coverage;
    return robust ? CombineMode::robust : CombineMode::scheduled;
}

using MergeImage = std::shared_ptr<kp::Image>;
using PackedStaging = std::shared_ptr<kp::TensorT<std::uint32_t>>;

// One sequence per alternate. Each slot owns its host writes and fence.
class MergeQueue {
  public:
    MergeQueue(gpu::ComputeContext&, Geometry, const PackedQuads& reference, const PackedQuads& kernelMap,
               CombineMode, bool trackDenoiseSupport = false, float sensorS = 0, float sensorO = 0,
               bool inspectProxy = false, CaptureTimings* wall = nullptr, CaptureTimings* device = nullptr);
    ~MergeQueue();
    MergeQueue(const MergeQueue&) = delete;
    MergeQueue& operator=(const MergeQueue&) = delete;

    void packBayer(const Sensor&, const std::vector<std::uint16_t>&, SampleFormat, float referenceExposure,
                   CaptureTimings*);
    void stagePacked(const PackedQuads&);
    struct RapidCache { MergeImage reference, stencil, proxy; };
    struct Recording {
        kp::Manager& gpu;
        const Geometry& geometry;
        std::shared_ptr<kp::Sequence> sequence;
        std::unique_ptr<GpuTimings> timestamps;
        TensorPass& warpPass;
        TensorPass& combinePass;
        TensorPass& guardPass;
        TensorPass& rapidProxyPass;
        MergeImage source, previous, next, aligned, kernelMap, motion, support;
        MergeImage alignedCoverage, laneSupport, squaredSupport;
        MergeImage guardPrevious, guardNext, guardSupport, guardSquares;
        const RapidCache& rapid;
        bool trackSupport;
        std::uint32_t frameIndex;
        std::uint32_t& exposureCount;

        template <class Shader>
        auto useProgram(TensorPass& pass, gpu::ShaderAsset<Shader> asset) {
            return pass.useProgram(gpu, *sequence, asset, geometry.rawHalfWidth + geometry.shiftX,
                                   geometry.rawHalfHeight + geometry.shiftY);
        }
        void mark(const char* stage) { if (timestamps) timestamps->begin(stage); }
        void publishWarp();
        void publishRapidProxy(const MergeImage& proxy);
    };

    Recording beginFrame(const Warp*, float noiseS, float noiseO, float exposure, CaptureTimings* gpuTimings);
    void submit(Recording&);
    void wait();
    void finishPhased(float sensorS, float sensorO, CaptureTimings* wall, CaptureTimings* device);
    std::vector<float> effectiveCounts();
    PackedStaging readAccumulator(CaptureTimings* timings = nullptr);
    std::array<PackedStaging, 3> inspect(const Recording&);
    std::vector<std::uint16_t> normalizedBayer(CaptureTimings*);

  private:
    struct Slot {
        TensorPass warpPass, combinePass, guardPass, rapidProxyPass;
        PackedStaging upload;
        MergeImage motion;
        std::shared_ptr<kp::TensorT<float>> motionUpload;
        std::shared_ptr<kp::Sequence> pending;
        std::unique_ptr<GpuTimings> timestamps;
        void wait();
    };

    kp::Manager& gpu;
    Geometry geometry;
    size_t packedWords;
    bool trackSupport;
    std::array<MergeImage, 2> accumulator;
    MergeImage aligned, kernelMap, support, sourceFrame, alignedCoverage, laneSupport, squaredSupport;
    RapidCache rapid;
    std::array<MergeImage, 2> guarded;
    MergeImage guardSupport, guardSquares;
    std::array<Slot, 2> slots;
    std::uint32_t frames = 0;
    // The reference already contributes one long exposure.
    std::uint32_t longCount = 2, shortCount = 1;

    std::uint32_t* inputData(CaptureTimings* = nullptr);
    void uploadMotion(kp::Sequence&, Slot&, const Warp&);
    MergeImage recordInputUpload(kp::Sequence&, Slot&, const Warp*);
};

void mergeStagedFrame(MergeQueue&, CombineMode, const Warp*, float noiseS, float noiseO, float exposure,
                      CaptureTimings* gpuTimings = nullptr);

} // namespace photon::esd4d
