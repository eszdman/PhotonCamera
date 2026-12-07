//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_SHARPEN2_SETTINGS
#define PHOTON_POST_SHARPEN2_SETTINGS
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
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "PostNodes.hpp"
#include "lsharpening3.hpp"
#include <algorithm>

namespace photon::post {
using namespace shaders;
namespace {
class Sharpen2 final : public DisplayNode {
    using DisplayNode::DisplayNode;
    void run(PostState&) override;
};
} // namespace

void Sharpen2::run(PostState& s) {
    auto program = s.passes.useProgram<lsharpening3>();
    program.setVar(lsharpening3::INSIZE, s.rgb.size);
    program.setVar(lsharpening3::strength, std::max(0.f, display.sharpness) * s.sharpenScale);
    program.setVar(lsharpening3::SHARPMAX, display.sharpen.sharpMax);
    program.setVar(lsharpening3::SHARPMIN, display.sharpen.sharpMin);
    program.setVar(lsharpening3::INTENSE, display.sharpen.denoiseActivity);
    program.setVar(lsharpening3::NOISES, s.settings.noiseS);
    program.setVar(lsharpening3::NOISEO, s.settings.noiseO);
    auto out = s.nextRgb();
    program.bindInputs(lsharpening3::InputBuffer(s.rgb)).writeTo(out);
    s.rgb = out;
}

PHOTON_NODE(Sharpen2, (const DisplaySettings&));
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
