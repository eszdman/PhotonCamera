//
// Created by eszdman on 21.11.2026.
//

#include "BurstPipeline.hpp"
#include "framework/kompute/ComputeContext.hpp"
#include <algorithm>
#include <cmath>
#include <stdexcept>

namespace photon::esd4d {
namespace {
class NormalizeFrames final : public BurstNode {
    void run(BurstState&) override;
};

Geometry validateInputs(const BurstOptions& options, const std::vector<BurstFrame>& frames) {
#if ESD4D_FLOWNET
    if (options.tunables.alignerSelect == AlignerSelect::flownet && !options.tunables.gyroOnly && !options.motion)
        throw std::invalid_argument("FlowNet alignment requires a motion provider");
#endif
    const auto& sensor = options.sensor;
    const auto geometry = geometryFor(sensor);
    if (frames.empty() || !std::isfinite(sensor.white) || !std::isfinite(options.sensorNoise.s) ||
        options.sensorNoise.s < 0 || !std::isfinite(options.sensorNoise.o) || options.sensorNoise.o < 0)
        throw std::invalid_argument("Invalid burst or sensor noise model");
    if (!std::all_of(sensor.black.begin(), sensor.black.end(),
                     [&](float b) { return std::isfinite(b) && b < sensor.white; }) ||
        !std::isfinite(std::exp2(options.mergeStrength)) ||
        !std::isfinite(options.tunables.noiseMpy) || options.tunables.noiseMpy < 0)
        throw std::invalid_argument("Invalid sensor levels or merge settings");
    return geometry;
}
} // namespace

void NormalizeFrames::run(BurstState& state) {
    const auto& options = state.options;
    auto& frames = state.frames;
    const auto geometry = validateInputs(options, frames);
    const bool streamAlternates = state.useHalide;
    for (auto& frame : frames) {
        if (!std::isfinite(frame.layerMultiplier) || frame.layerMultiplier <= 0 ||
            !std::isfinite(frame.exposure()))
            throw std::invalid_argument("Invalid exposure multiplier");
        if (frame.hasPacked()) {
            // The detector and alignment worker can read the same packed alternates.
            const size_t packedBytes = frame.packedSpan != nullptr ? frame.packedSpanBytes : frame.packedRaw10.size();
            if (packedBytes < (uint64_t(options.sensor.width) * options.sensor.height * 10 + 7) / 8)
                throw std::invalid_argument("Invalid packed RAW10 plane");
            if (!streamAlternates || &frame == &frames.front()) frame.useDecodedRaw10(frame.unpackRaw10(options.sensor));
        } else {
            normalizeBayer(options.sensor, frame.pixels, frame.format);
            frame.format = SampleFormat::NormalizedF16;
        }
    }
    checkMergeLimits(state.context, geometry, options.tunables.mergeType != MergeType::current);
    state.result.geometry = geometry;
}

PHOTON_NODE(NormalizeFrames, ());
} // namespace photon::esd4d
