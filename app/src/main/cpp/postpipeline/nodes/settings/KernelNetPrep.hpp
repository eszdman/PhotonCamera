#pragma once
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct KernelNetPrep {
    TUNABLE("Upscale", "Single-frame KernelNet sigma multiplier",
            "Scales the noise sigma fed to KernelNet when params are inferred for a single-frame crop (multi-frame crops reuse the merge params)",
            0.1f, 20.0f, 0.05f)
    float singleSigmaMpy = 1.0f;
};
} // namespace photon::post::settings
