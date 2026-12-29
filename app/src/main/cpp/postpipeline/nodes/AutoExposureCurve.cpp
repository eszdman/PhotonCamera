//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_AUTOEXPOSURECURVE_SETTINGS
#define PHOTON_POST_AUTOEXPOSURECURVE_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct AutoExposureCurve {
    TUNABLE("Auto Exposure", "Histogram size", "Histogram bin count", 256, 16384, 16)
    int histSize = 256;

    TUNABLE("Auto Exposure", "Target Brightness", "", 0, 255.0f, 0.01)
    float target = 128.0f;

    TUNABLE("Auto Exposure", "Noise Max", "", 0, 1.0f, 0.01)
    float noiseMax = 0.03f;

    TUNABLE("Auto Exposure", "Gain Max", "", 0, 20.0f, 0.01)
    float gainMax = 9.0f;

    TUNABLE_OPTION("Auto Exposure", "Enable WhitePoint Search",
            "Enable white point search for Reinhard tone mapping")
    bool enableWP = true;

    TUNABLE("Auto Exposure", "WhitePoint apply level",
            "Lower level disables white point, higher level applies full",
            0.0f, 1.0f, 0.1f)
    float whiteApply = 0.8f;

    TUNABLE("Auto Exposure", "Fill coefficient",
            "Lower fill ratio can skip right histogram value peaks for HDR scenarios",
            0.0f, 1.0f, 0.01f)
    float fillCoefficient = 0.99f;

    TUNABLE("Auto Exposure", "Apply gamma mix", "Blend between AE color space sRGB-linear", 0.0f, 1.0f, 0.01f)
    float applyGammaMix = 0.05f;

    TUNABLE_OPTION("Auto Exposure", "Highlight Compression",
            "Adaptive highlight shoulder: smoothly compress the top of the range on HDR scenes instead of clipping to flat white")
    bool highlightCompression = true;

    TUNABLE("Auto Exposure", "Highlight Knee Max",
            "Shoulder start when almost nothing clips (higher = later rolloff)",
            0.6f, 1.0f, 0.01f)
    float kneeMax = 0.9f;

    TUNABLE("Auto Exposure", "Highlight Knee Min",
            "Shoulder start at heavy clipping (lower = stronger highlight compression)",
            0.3f, 1.0f, 0.01f)
    float kneeMin = 0.55f;

    TUNABLE("Auto Exposure", "Highlight Clip Ref",
            "Clipped image fraction at which the knee reaches its minimum",
            0.01f, 0.5f, 0.01f)
    float kneeRef = 0.1f;

    TUNABLE("Auto Exposure", "Highlight Clip Tolerance",
            "Response headroom above display white before a pixel counts as clipped; absorbs bin quantization so an exactly-white highlight pile does not trigger the shoulder",
            0.0f, 0.2f, 0.01f)
    float clipTolerance = 0.03f;

    TUNABLE_OPTION("Auto Exposure", "Adaptive WhitePoint",
            "Measure the scene white above display white and divide the input by it in initial.glsl, folding over-range highlight detail below display white")
    bool adaptiveWhitePointEnable = true;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "PostNodes.hpp"
#include "Histogram.hpp"
#include "halfConvert.h"
#include "../ExposureCurve.hpp"

namespace photon::post {
namespace {
class AutoExposureCurve final : public ToneNode {
    using ToneNode::ToneNode;
    void run(PostState&) override;
};
} // namespace

void AutoExposureCurve::run(PostState& s) {
    const auto& t = tone.exposure;
    auto extent = exposure::channelExtent(s.settings.whitePoint);
    std::array<float, 3> inverse{};
    for (int c = 0; c < 3; ++c) inverse[c] = 1 / extent[c];
    auto hist = rgbHistogram(s, t.histSize, inverse);
    std::vector<float> mapped(hist.size());
    std::vector<uint16_t> curve(1024);
    exposure::build(t, hist, extent, s.settings.noiseS * .5 + s.settings.noiseO,
                    s.adaptiveWhitePoint, mapped, [&](int i, float value) { curve[i] = f32ToF16(value); },
                    s.rawClipLevel > 1.f);
    Size size{int(curve.size()), 1};
    s.exposureCurve = {s.uploadHalf(curve.data(), size, 1), size};
}

PHOTON_NODE(AutoExposureCurve, (const ToneSettings&));
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
