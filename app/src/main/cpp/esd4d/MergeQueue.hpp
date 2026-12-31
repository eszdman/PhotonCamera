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

// The binding formats are reflected per family. Choose the asset and its port
// types together; using a half shader with a float storage view is not valid.
template <class Half, class Full, class Record>
void recordPrecision(bool extended, gpu::ShaderAsset<Half> half, gpu::ShaderAsset<Full> full, Record record) {
    if (extended) record(Full{}, full);
    else record(Half{}, half);
}

// One sequence per alternate. Each slot owns its host writes and fence.
class MergeQueue {
  public:
    MergeQueue(gpu::ComputeContext&, Geometry, const PackedQuads& reference, const PackedQuads& kernelMap,
               CombineMode, bool trackDenoiseSupport = false, float sensorS = 0, float sensorO = 0,
               CaptureTimings* wall = nullptr, CaptureTimings* device = nullptr, bool extendedPrecision = false);
    ~MergeQueue();
    MergeQueue(const MergeQueue&) = delete;
    MergeQueue& operator=(const MergeQueue&) = delete;

    void packBayer(const Sensor&, const std::vector<std::uint16_t>&, SampleFormat, float referenceExposure,
                   CaptureTimings*);
    void stagePacked(const PackedQuads&);
    struct RapidCache { MergeImage reference, stencil; };
    struct Recording {
        kp::Manager& gpu;
        const Geometry& geometry;
        std::shared_ptr<kp::Sequence> sequence;
        std::unique_ptr<GpuTimings> timestamps;
        TensorPass& proxyPass;
        TensorPass& warpPass;
        TensorPass& combinePass;
        TensorPass& guardPass;
        MergeImage source, previous, next, aligned, kernelMap, motion, support;
        MergeImage alignedCoverage, laneSupport, squaredSupport;
        MergeImage guardPrevious, guardNext, guardSupport, guardSquares;
        const RapidCache& rapid;
        bool trackSupport, extendedPrecision;
        std::uint32_t frameIndex;
        std::uint32_t& exposureCount;

        template <class Shader>
        auto useProgram(TensorPass& pass, gpu::ShaderAsset<Shader> asset) {
            return pass.useProgram(gpu, *sequence, asset, geometry.rawHalfWidth + geometry.shiftX,
                                   geometry.rawHalfHeight + geometry.shiftY);
        }
        void mark(const char* stage) { if (timestamps) timestamps->begin(stage); }
        void syncProxy();
        void publishWarp();
    };

    Recording beginFrame(const Warp*, float noiseS, float noiseO, float exposure, CaptureTimings* gpuTimings);
    void submit(Recording&);
    void wait();
    void finishFusion(float sensorS, float sensorO, bool cleanup, CaptureTimings* wall, CaptureTimings* device);
    std::vector<float> effectiveCounts();
    PackedStaging readAccumulator(CaptureTimings* timings = nullptr);
    std::array<PackedStaging, 3> inspect(const Recording&);
    std::vector<std::uint16_t> normalizedBayer(CaptureTimings*, std::vector<std::uint16_t> output = {});

  private:
    struct Slot {
        TensorPass proxyPass, warpPass, combinePass, guardPass;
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
    bool trackSupport, extendedPrecision;
    std::array<MergeImage, 2> accumulator;
    MergeImage aligned, kernelMap, support, sourceFrame, alignedCoverage, laneSupport, squaredSupport;
    RapidCache rapid;
    std::array<MergeImage, 2> guarded;
    MergeImage guardSupport, guardSquares, finalCounts;
    MergeImage recordRapidCounts(kp::Sequence&, TensorPass&);
    std::array<Slot, 2> slots;
    std::uint32_t frames = 0, resampledFrames = 0;
    // The reference already contributes one long exposure.
    std::uint32_t longCount = 2, shortCount = 1;

    std::uint32_t* inputData(CaptureTimings* = nullptr);
    void uploadMotion(kp::Sequence&, Slot&, const Warp&);
    MergeImage recordInputUpload(kp::Sequence&, Slot&, const Warp*);
};

void mergeStagedFrame(MergeQueue&, CombineMode, const Warp*, float noiseS, float noiseO, float exposure,
                      CaptureTimings* gpuTimings = nullptr);

} // namespace photon::esd4d
