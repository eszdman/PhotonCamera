//
// Created by eszdman on 21.11.2026.
//

#include "PostNodes.hpp"
#include "capturesharpening.hpp"
#include <algorithm>

namespace photon::post {
using namespace shaders;

namespace {
class CaptureSharpening final : public DisplayNode {
    using DisplayNode::DisplayNode;
    void run(PostState&) override;
};
} // namespace

void CaptureSharpening::run(PostState& s) {
    auto program = s.passes.useProgram<capturesharpening>();
    program.setVar(capturesharpening::INSIZE, s.rgb.size);
    program.setVar(capturesharpening::SHARPSTR,
                   display.captureIntensity * (.2f + std::min(display.sharpness, 0.f)) / .2f * s.sharpenScale);
    program.setVar(capturesharpening::SHARPSIZEKER, display.captureRadius);
    auto out = s.nextRgb();
    program.bindInputs(capturesharpening::InputBuffer(s.rgb)).writeTo(out);
    s.rgb = out;
}

PHOTON_NODE(CaptureSharpening, (const DisplaySettings&));
} // namespace photon::post
