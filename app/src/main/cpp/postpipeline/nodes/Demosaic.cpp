//
// Created by eszdman on 21.11.2026.
//

#include "postpipeline/PostGraph.hpp"
#include "demosaicp1.hpp"
#include "demosaicp2.hpp"

namespace photon::post {
using namespace shaders;

namespace {
class Demosaic final : public PostNode {
    void run(PostState&) override;
};
} // namespace

void Demosaic::run(PostState& s) {
    auto green = s.packedScalar(s.image);
    s.passes.useProgram<demosaicp1>().bindInputs(demosaicp1::RawBuffer(s.cfa)).writeTo(green);
    const auto& wp = s.settings.whitePoint;
    auto program = s.passes.useProgram<demosaicp2>();
    program.setVar(demosaicp2::neutral, {wp[0], wp[1], wp[1], wp[2]});
    program.bindInputs(demosaicp2::RawBuffer(s.cfa), demosaicp2::GreenBuffer(green)).writeTo(s.rgb);
}

PHOTON_NODE(Demosaic, ());
} // namespace photon::post
