//
// Created by eszdman on 20.11.2026.
//

#pragma once

#ifdef PHOTON_DISCOVER_TUNABLES
#include "../nodes/RepairHotPixels.cpp"
#include "../nodes/EstimateNoise.cpp"
#include "../ESD4D.cpp"
#include "../nodes/Alignment.cpp"
#include "../nodes/MergeFrames.cpp"
#else
#include "Esd4dNodes.hpp"
#endif

namespace photon::esd4d {

// One preferences/JNI snapshot. Each processing stage declares the settings it owns.
struct TUNABLE_GROUP("ESD4D") Esd4dTunables : RepairHotPixels::Settings,
                                             EstimateNoise::Settings,
                                             Esd4dPipelineSettings,
                                             HalideMatcherSettings,
                                             MergeFrames::Settings {};
} // namespace photon::esd4d
