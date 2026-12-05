//
// Created by eszdman on 19.11.2026.
//

#pragma once
#include "Burst.hpp"
namespace photon::esd4d {
struct CalibratedNoise {
    NoiseModel applied;
    std::optional<NoiseModel> measured;
    float confidence = 0;
};
CalibratedNoise calibrateNoise(const BurstOptions&, const Geometry&, const std::vector<float>& guide,
                               float layerMultiplier);
} // namespace photon::esd4d
