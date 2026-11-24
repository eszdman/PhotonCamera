#pragma once
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct Sharpen2 {
    TUNABLE("Unsharp mask", "Sharp Size", "Size parameter for sharpening", 0.0f, 2.0f, 0.01f)
    float sharpSize = 0.8f;

    TUNABLE("Unsharp mask", "Sharp Min", "Minimum sharpening threshold", 0.0f, 2.0f, 0.01f)
    float sharpMin = 0.25f;

    TUNABLE("Unsharp mask", "Sharp Max", "Maximum sharpening threshold", 0.0f, 2.0f, 0.01f)
    float sharpMax = 1.0f;

    TUNABLE("Unsharp mask", "Denoise Activity", "Denoise intensity parameter", 0.0f, 1.0f, 0.01)
    float denoiseActivity = 0.0f;
};
} // namespace photon::post::settings
