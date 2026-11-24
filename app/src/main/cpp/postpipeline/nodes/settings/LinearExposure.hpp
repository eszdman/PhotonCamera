#pragma once
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct LinearExposure {
    TUNABLE("Sky Exposure", "Histogram size", "Histogram bin count", 256, 16384, 16)
    int histSize = 1024;

    TUNABLE("Sky Exposure", "Midtone Anchor",
            "Linear luminance target for the 50th percentile",
            0.005f, 0.200f, 0.005f)
    float midAnchor = 0.050f;

    TUNABLE("Sky Exposure", "Highlight Anchor",
            "Linear luminance target for the 90th percentile",
            0.020f, 0.500f, 0.005f)
    float highAnchor = 0.180f;

    TUNABLE("Sky Exposure", "Gain Min", "Lower clamp of the estimated display gain", 0.25f, 4.0f, 0.25f)
    float gainMin = 1.0f;

    TUNABLE("Sky Exposure", "Gain Max", "Upper clamp of the estimated display gain", 1.0f, 16.0f, 1.0f)
    float gainMax = 16.0f;
};
} // namespace photon::post::settings
