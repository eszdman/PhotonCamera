//
// Created by eszdman on 21.11.2026.
//

#include "postpipeline/PostGraph.hpp"
#include "monochrome.hpp"

namespace photon::post {
using namespace shaders;

namespace {
class MonoDemosaic final : public PostNode {
    void run(PostState&) override;
};
} // namespace

void MonoDemosaic::run(PostState& s) {
    auto program = s.passes.useProgram<monochrome>();
    program.setVar(monochrome::blackLevel, s.settings.monoBlackLevel);
    program.bindInputs(monochrome::RawBuffer(s.cfa)).writeTo(s.rgb);
}

PHOTON_NODE(MonoDemosaic, ());
} // namespace photon::post
