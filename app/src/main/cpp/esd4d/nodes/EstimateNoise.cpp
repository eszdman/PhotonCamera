#ifndef PHOTON_ESD4D_ESTIMATENOISE_NODE
#define PHOTON_ESD4D_ESTIMATENOISE_NODE

#include "esd4d/nodes/BurstNode.hpp"
#include "framework/tuning/Annotations.hpp"

namespace photon::esd4d {

class EstimateNoise final : public BurstNode {
  public:
    struct Settings {
        TUNABLE_OPTION("Merge", "Enable Adaptive Noise Model",
                "Estimate shot and read noise from the reference KernelNet guide")
        bool enableAdaptiveNoise = true;

        TUNABLE_OPTION("Merge", "Enable Adaptive Noise Storage",
                "Record confident image estimates in the per-camera noise map")
        bool enableNoiseStore = true;

    };

    void run(BurstState&) override;
};

} // namespace photon::esd4d
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "BurstPipeline.hpp"
#include "../../noise/ImageNoise.hpp"
#include "Noise.hpp"
#include <stdexcept>

namespace photon::esd4d {
CalibratedNoise calibrateNoise(const BurstOptions& opt, const Geometry& geometry,
                               const std::vector<float>& guide, float layerMultiplier) {
    if (!opt.tunables.enableAdaptiveNoise)
        return {opt.sensorNoise, {}};
    const int width = geometry.rawHalfWidth + geometry.shiftX;
    const int height = geometry.rawHalfHeight + geometry.shiftY;
    const int pitch = kernelLumaWidth(geometry);
    if (guide.size() != size_t(pitch) * height)
        throw std::invalid_argument("Invalid noise guide size");
    const auto result = noise::predictGuide(guide.data(), width, height, pitch, layerMultiplier);
    const NoiseModel predicted{result.shot, result.offset};
    auto applied = result.usable || opt.sensorNoise.s <= 0 ? predicted : opt.sensorNoise;
    if (opt.tunables.enableNoiseStore) {
        auto stored = opt.calibration.prior;
        if (result.eligibleForMemory && opt.calibration.commit) {
            if (auto updated = opt.calibration.commit(predicted, result.confidence))
                stored = updated;
        }
        if (stored)
            applied = *stored;
    }
    return {applied, result.usable ? std::optional<NoiseModel>(predicted) : std::nullopt, result.confidence};
}

void EstimateNoise::run(BurstState& state) {
    const auto noise = calibrateNoise(state.options, state.result.geometry, state.reference.guide,
                                     state.frames.front().layerMultiplier);
    state.result.appliedNoise = noise.applied;
    state.result.measuredNoise = noise.measured;
    state.result.noiseConfidence = noise.confidence;
}

} // namespace photon::esd4d
#endif // PHOTON_DISCOVER_TUNABLES
