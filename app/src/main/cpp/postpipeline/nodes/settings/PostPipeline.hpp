#pragma once
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct PostPipeline {
    TUNABLE("Demosaic", "Demosaicing Method",
            "0 = Demosaic (compatibility mode), 1 = New demosaicing (better quality)",
            0.0f, 1.0f, 1.0f)
    int demosaicingMethod = 1;

    enum class TonePipeline {
        curve TUNABLE_LABEL("Curve (exposure curve into Initial)"),
        sky TUNABLE_LABEL("Sky (Headroom)"),
        modern TUNABLE_VALUE("new") TUNABLE_LABEL("New (simplified)"),
        off TUNABLE_LABEL("Off (linear passthrough)")
    };

    TUNABLE_OPTION("Color & Tone", "Tone Pipeline",
            "Curve: AutoExposureCurve bakes an exposure curve consumed by Initial; Sky: linear-histogram exposure + log-headroom tone mapping; Off: no tone/color stage")
    TonePipeline tonePipeline = TonePipeline::curve;

    enum class SharpeningType {
        deconvolution TUNABLE_LABEL("Capture deconvolution"),
        unsharp TUNABLE_LABEL("Unsharp mask"),
        off TUNABLE_LABEL("Off")
    };

    TUNABLE_OPTION("Sharpening", "Sharpening type",
            "Capture deconvolution restores linear detail; Unsharp mask uses the two post-tone sharpening stages; Off skips sharpening")
    SharpeningType sharpeningType = SharpeningType::deconvolution;

    TUNABLE("Upscale", "Upscale sharpen scale",
            "Scales sharpening strength for cropped captures",
            0.0f, 1.0f, 0.05f)
    float upscaleSharpenScale = 0.4f;

    TUNABLE_OPTION("Debug", "Tiled Compare Harness",
            "Debug-only: compare tiled vs full-frame renders for bit-exactness (maxDiff must be 0). Consumed by the Phase-1 tile driver; inert until then.")
    bool debugTiledCompare = false;
};
} // namespace photon::post::settings
