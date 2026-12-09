#pragma once
#include <mutex>
#include <atomic>

#include "esd4d/Merge.hpp"
#include "Shader.hpp"
#include "framework/kompute/ComputeContext.hpp"
#include "framework/kompute/GpuTimings.hpp"

namespace photon::esd4d {

struct BurstFrame;

enum class CombineMode { robust, scheduled, coverage };
inline CombineMode combineMode(bool robust, bool coverage) {
    if (coverage) return CombineMode::coverage;
    return robust ? CombineMode::robust : CombineMode::scheduled;
}

using QuadBuffer = std::shared_ptr<kp::TensorT<std::uint32_t>>;
using FloatBuffer = std::shared_ptr<kp::TensorT<float>>;

// One sequence per alternate. Each slot owns its host writes and fence.
class MergeQueue {
  public:
    MergeQueue(gpu::ComputeContext&, Geometry, const PackedQuads& reference, const PackedQuads& kernelMap,
               CombineMode, bool mappedInput, bool trackDenoiseSupport = false, bool readAligned = false);
    ~MergeQueue();
    MergeQueue(const MergeQueue&) = delete;
    MergeQueue& operator=(const MergeQueue&) = delete;

    void packBayer(const Sensor&, const std::vector<std::uint16_t>&, SampleFormat, float referenceExposure,
                   CaptureTimings*);
    void stagePacked(const PackedQuads&);
    struct Recording {
        kp::Manager& gpu;
        const Geometry& geometry;
        std::shared_ptr<kp::Sequence> sequence;
        std::unique_ptr<GpuTimings> timestamps;
        TensorPass& warpPass;
        TensorPass& combinePass;
        QuadBuffer source, previous, next, aligned, kernelMap;
        FloatBuffer motion, support;
        std::uint32_t frameIndex;
        std::uint32_t& exposureCount;

        template <class Shader>
        auto useProgram(TensorPass& pass, gpu::ShaderAsset<Shader> asset) {
            return pass.useProgram(gpu, *sequence, asset, geometry.rawHalfWidth + geometry.shiftX,
                                   geometry.rawHalfHeight + geometry.shiftY);
        }
        void mark(const char* stage) { if (timestamps) timestamps->begin(stage); }
        void makeReadable(const QuadBuffer& written);
    };

    Recording beginFrame(const Warp*, float noiseS, float noiseO, float exposure, CaptureTimings* gpuTimings);
    void submit(Recording&);
    void wait();
    std::vector<float> effectiveCounts();
    // Packs one alternate into its merge slot's upload buffer. Called by
    // alignment workers after estimating the frame (position = merge order
    // index, so the slot is deterministic); waits the slot's previous GPU
    // submission before overwriting the buffer.
    void packAlternate(size_t position, const Sensor& sensor, const BurstFrame& frame,
                       float referenceExposure);
    int64_t packNanos() const { return packNanos_.load(); }
    int64_t acquireNanos() const { return acquireNanos_.load(); }
    bool mappedInput() const { return mappedBayerInput; }
    kp::TensorT<std::uint32_t>& readAccumulator(CaptureTimings* timings = nullptr);
    std::vector<std::uint16_t> normalizedBayer(CaptureTimings*);

  private:
    struct Slot {
        std::mutex mutex;
        TensorPass warpPass, combinePass;
        QuadBuffer upload;
        FloatBuffer motion;
        std::shared_ptr<kp::Sequence> pending;
        std::unique_ptr<GpuTimings> timestamps;
        void wait();
    };

    kp::Manager& gpu;
    Geometry geometry;
    bool mappedBayerInput;
    std::array<QuadBuffer, 2> accumulator;
    QuadBuffer aligned, kernelMap;
    FloatBuffer support;
    QuadBuffer sourceFrame;
    std::array<Slot, 2> slots;
    // Async initial uploads (reference accumulator + kernel map), awaited
    // lazily at the first beginFrame so the transfers overlap matching.
    std::shared_ptr<kp::Sequence> initialUpload_;
    std::atomic<int64_t> packNanos_{0};
    std::atomic<int64_t> acquireNanos_{0};
    std::uint32_t frames = 0;
    // The reference already contributes one long exposure.
    std::uint32_t longCount = 2, shortCount = 1;

    std::uint32_t* inputData(CaptureTimings* = nullptr);
    void uploadMotion(kp::Sequence&, Slot&, const Warp&);
    QuadBuffer recordInputUpload(kp::Sequence&, Slot&, unsigned current, const Warp*);
};

void mergeStagedFrame(MergeQueue&, CombineMode, const Warp*, float noiseS, float noiseO, float exposure,
                      CaptureTimings* gpuTimings = nullptr);

} // namespace photon::esd4d
