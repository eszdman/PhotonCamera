#pragma once
#include "framework/tuning/Annotations.hpp"
#include "framework/tuning/FilePath.hpp"

namespace photon::post::settings {
struct Initial {
    TUNABLE("Color & Tone", "Gamma Coefficient", "", 1.0f, 3.0f, 0.01)
    float gammaKoefficientGenerator = 2.2f;

    TUNABLE("Color & Tone", "Gamma Model X1", "", -20.0f, 20.0f, 0.01)
    float gammax1 = 7.1896f;

    TUNABLE("Color & Tone", "Gamma Model X2", "", -100.0f, 100.0f, 0.01)
    float gammax2 = -50.8195f;

    TUNABLE("Color & Tone", "Gamma Model X3", "", -200.0f, 200.0f, 0.01)
    float gammax3 = 129.3564f;

    TUNABLE("Color & Tone", "Tonemap X1", "", -2.0f, 2.0f, 0.01)
    float tonemapx1 = 0.0f;

    TUNABLE("Color & Tone", "Tonemap X2", "", -5.0f, 5.0f, 0.01)
    float tonemapx2 = 2.125f;

    TUNABLE("Color & Tone", "Tonemap X3", "", -5.0f, 5.0f, 0.01)
    float tonemapx3 = -1.333f;

    TUNABLE("Color & Tone", "Saturation Const", "", 0, 3.0f, 0.01)
    float saturationConst = 1.0f;

    TUNABLE("Color & Tone", "Saturation Gauss", "", 0, 3.0f, 0.01)
    float saturationGauss = 1.5f;

    TUNABLE("Color & Tone", "Saturation Red", "", 0, 3.0f, 0.01)
    float saturationRed = 1.0f;

    TUNABLE("Color & Tone", "Epsilon", "", 0, 0.01f, 0.0001f)
    float eps = 0.0008f;

    TUNABLE("Color & Tone", "Highlight Softness",
            "Soft clamp knee for highlights; lower value rolls highlights off sooner",
            0.5f, 1.0f, 0.01f)
    float highlightSoftness = 0.8f;

    TUNABLE("Color & Tone", "Vignette Correction", "", 0, 2.0f, 0.01)
    float vignetteCorrection = 1.0f;

    TUNABLE("Color & Tone", "Tone Mix", "", 0, 1.0f, 0.01)
    float toneMix = 0.5f;

    TUNABLE("Color & Tone", "LTM Mix", "", 0, 1.0f, 0.01)
    float ltmMix = 0.0f;

    TUNABLE_FILE("Color & Tone", "LUT selector",
            "Select a square CLUT PNG or Adobe .cube LUT",
            512, 1000, 1728, 2744, 4096)
    photon::tuning::FilePath postlut;
};
} // namespace photon::post::settings
