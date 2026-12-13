//
// Created by eszdman on 20.11.2026.
//

#pragma once

#include "Esd4dNodes.hpp"

namespace photon::esd4d {

// One preferences/JNI snapshot. Each processing stage declares the settings it owns.
struct TUNABLE_GROUP("ESD4D") Esd4dTunables
    : RepairHotPixelsSettings, EstimateNoiseSettings, Esd4dPipelineSettings,
      HalideMatcherSettings, MergeFramesSettings {};
} // namespace photon::esd4d

#ifndef PHOTON_DISCOVER_TUNABLES
#include "framework/tuning/Loader.hpp"
#include "Esd4dBindings.inc"

namespace photon::tuning {
template<>
constexpr std::string_view canonicalChoice<esd4d::MergeType>(std::string_view value) {
    if (value == "tangent") return "rapid";
    if (value == "hybrid") return "phased";
    return value;
}
} // namespace photon::tuning

namespace photon::esd4d {
using Esd4dSchema = tuning::Schema<Esd4dTunables>;

inline Esd4dTunables unpackTunables(const double* values, std::size_t size) {
    return tuning::unpack<Esd4dTunables>(values, size);
}

inline Esd4dTunables loadTunables(std::istream& input, Esd4dTunables defaults = {}) {
    return tuning::load(input, defaults);
}
} // namespace photon::esd4d
#endif
