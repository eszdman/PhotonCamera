//
// Created by eszdman on 21.11.2026.
//

#include "PostNodes.hpp"
#include "correctingflow.hpp"

namespace photon::post {
using namespace shaders;

namespace {
class CorrectingFlow final : public DisplayNode {
    using DisplayNode::DisplayNode;
    void run(PostState&) override;
};
} // namespace

void CorrectingFlow::run(PostState& s) {
    const auto& c = display.aberration;
    auto program = s.passes.useProgram<correctingflow>();
    program.setVar(correctingflow::C, {c[0], c[1]});
    program.setVar(correctingflow::RC, {c[2], c[3]});
    program.setVar(correctingflow::GC, {c[4], c[5]});
    program.setVar(correctingflow::BC, {c[6], c[7]});
    auto out = s.nextRgb();
    program.bindInputs(correctingflow::InputBuffer(s.rgb)).writeTo(out);
    s.rgb = out;
}

PHOTON_NODE(CorrectingFlow, (const DisplaySettings&));
} // namespace photon::post
