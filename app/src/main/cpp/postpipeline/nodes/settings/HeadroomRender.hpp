#pragma once
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct HeadroomRender {
    TUNABLE("Color & Tone", "Output Exposure",
            "Global linear output scale (~-0.32 EV at 0.80)",
            0.50f, 1.20f, 0.01f)
    float outputExposureScale = 0.80f;

    TUNABLE("Color & Tone", "Headroom Scale",
            "Fraction of the display gain treated as scene white headroom",
            0.50f, 1.20f, 0.01f)
    float headroomScale = 0.90f;

    TUNABLE("Color & Tone", "Headroom Max",
            "Upper clamp of the scene white headroom; keep above 0.9*Gain Max (14.4 at Gain Max 16) or high-gain scenes clip highlights flat",
            1.0f, 20.0f, 0.5f)
    float sceneWhiteMax = 14.5f;
};
} // namespace photon::post::settings
