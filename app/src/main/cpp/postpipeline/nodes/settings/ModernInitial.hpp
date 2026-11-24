#pragma once
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct ModernInitial {
    TUNABLE("Color & Tone", "Highlight Range",
            "Reinhard white point scale over the lens-shading gain map; higher = later highlight rolloff",
            1.0f, 4.0f, 0.01)
    float highlightRange = 1.0f;

    TUNABLE("Color & Tone", "Base Contrast",
            "Extra S-curve on top of the contrast slider; 0 (default) keeps the raw-editor linear match",
            0.0f, 1.0f, 0.01)
    float baseContrast = 0.0f;
};
} // namespace photon::post::settings
