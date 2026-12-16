#ifndef PHOTON_ESD4D_ESTIMATENOISE_NODE
#define PHOTON_ESD4D_ESTIMATENOISE_NODE

#include "framework/tuning/Annotations.hpp"

namespace photon::esd4d {

struct EstimateNoiseSettings {
    TUNABLE_OPTION("Merge", "Enable Adaptive Noise Model",
            "Estimate shot and read noise from the reference KernelNet guide")
    bool enableAdaptiveNoise = true;

    TUNABLE_OPTION("Merge", "Enable Adaptive Noise Storage",
            "Record confident image estimates in the per-camera noise map")
    bool enableNoiseStore = true;
};

} // namespace photon::esd4d
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "BurstPipeline.hpp"
#include "../../noise/ImageNoise.hpp"
#include <stdexcept>

namespace photon::esd4d {
namespace {
class EstimateNoise final : public BurstNode {
    void run(BurstState&) override;
};
} // namespace

void EstimateNoise::run(BurstState& state) {
    const auto& opt = state.options;
    const auto& geometry = state.result.geometry;
    const auto& guide = state.reference.guide;
    const int width = geometry.rawHalfWidth + geometry.shiftX;
    const int height = geometry.rawHalfHeight + geometry.shiftY;
    const int pitch = kernelLumaWidth(geometry);
    if (guide.size() != size_t(pitch) * height)
        throw std::invalid_argument("Invalid noise guide size");
    const auto result = noise::predictGuide(guide.data(), width, height, pitch, state.frames.front().layerMultiplier,
                                            opt.calibration.allowLowCoverage);
    const NoiseModel predicted{result.shot, result.offset};
    // Live capture gates its lookup on enableNoiseStore. A read-only prior
    // embedded in a CRAW is independent of that device storage preference.
    auto prior = opt.calibration.prior;
    if (opt.tunables.enableNoiseStore && result.eligibleForMemory && opt.calibration.commit) {
        if (auto updated = opt.calibration.commit(predicted, result.confidence))
            prior = updated;
    }
    state.result.appliedNoise = prior.value_or(result.usable || opt.sensorNoise.s <= 0 ? predicted : opt.sensorNoise);
    state.result.measuredNoise = result.usable ? std::optional<NoiseModel>(predicted) : std::nullopt;
    state.result.noiseConfidence = result.confidence;
}

PHOTON_NODE(EstimateNoise, ());
} // namespace photon::esd4d
#endif // PHOTON_DISCOVER_TUNABLES
