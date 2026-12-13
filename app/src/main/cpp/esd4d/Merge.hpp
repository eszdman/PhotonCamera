//
// Created by eszdman on 19.11.2026.
//

#pragma once
#include "framework/CaptureTimings.hpp"
#include "Esd4dNodes.hpp"

#include <array>
#include <cstdint>
#include <memory>
#include <vector>

namespace photon::gpu { class ComputeContext; }

namespace photon::esd4d {

// Two uint32 words per quad. Each word holds two IEEE binary16 values,
// low lane first, in ESD4D's packed CFA order.
using PackedQuads = std::vector<std::uint32_t>;

struct Geometry {
    std::int32_t rawHalfWidth, rawHalfHeight;
    std::int32_t shiftX, shiftY;
    std::int32_t kernelWidth, kernelHeight;
};

void checkMergeLimits(const gpu::ComputeContext&, const Geometry&, bool perLaneSupport);

enum class MotionModel { tiles, gyro, flowNet };

// Per-frame field, in the layout exported by ESD4D's aligners. Atlas vectors
// store integer displacement / rawHalf in xy and fractional displacement in zw.
// FlowNet supplies dense xy displacement directly in packed-pixel units.
struct Warp {
    MotionModel motionModel = MotionModel::tiles;
    HalideMergeSampling sampling = HalideMergeSampling::texel;
    int fieldWidth = 1, fieldHeight = 1, tile = 16;
    std::vector<float> field{0, 0, 0, 0};
    bool interpolateMotion = false;
    float residualStrength = 0, sensorNoiseS = 0, sensorNoiseO = 0;
    std::array<float, 9> homography{1, 0, 0, 0, 1, 0, 0, 0, 1}; // column major
};

// One burst. Both the reference and aligned inputs are in packed coordinates,
// with dimensions rawHalf + shift. The KernelNet map stays fixed for the burst.
struct Sensor;
enum class SampleFormat;
class RobustMerge {
  public:
    RobustMerge(Geometry geometry, const PackedQuads& reference, const PackedQuads& kernelMap,
                bool residualRobustness = true);
    RobustMerge(std::shared_ptr<gpu::ComputeContext>, Geometry, const PackedQuads& reference,
                const PackedQuads& kernelMap, bool residualRobustness, bool mappedBayerInput = false,
                bool cfaCoverage = false);
    ~RobustMerge();
    void addAligned(const PackedQuads& frame, float noiseS, float noiseO, float exposure);
    void addFrame(const PackedQuads& source, const Warp& warp, float noiseS, float noiseO,
                  float exposure);
    // Queues inputs in order. A full two-frame queue waits for its oldest slot.
    // The caller can release the input on return. result() drains both slots.
    void submitFrame(const PackedQuads& source, const Warp& warp, float noiseS, float noiseO,
                     float exposure);
    void submitBayer(const Sensor&, const std::vector<std::uint16_t>&, SampleFormat, float referenceExposure,
                     const Warp&, float noiseS, float noiseO, float exposure, CaptureTimings* timings = nullptr,
                     CaptureTimings* gpuTimings = nullptr);
    PackedQuads result() const;
    std::vector<std::uint16_t> normalizedBayer(CaptureTimings* timings = nullptr) const;

  private:
    struct Replay;
    std::unique_ptr<Replay> replay_;
};

} // namespace photon::esd4d
