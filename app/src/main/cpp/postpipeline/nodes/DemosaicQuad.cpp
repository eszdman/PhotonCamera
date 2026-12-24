//
// Created by eszdman on 21.11.2026.
//

#include "postpipeline/PostGraph.hpp"
#include "demosaicp0quad.hpp"
#include "demosaicp12quad.hpp"
#include "demosaicp2quad.hpp"

namespace photon::post {
using namespace shaders;

namespace {
class DemosaicQuad final : public PostNode {
    void run(PostState&) override;
};
} // namespace

void DemosaicQuad::run(PostState& s) {
    auto grad = s.rgba(s.image);
    auto green = s.packedScalar(s.image);
    s.passes.useProgram<demosaicp0quad>().bindInputs(demosaicp0quad::RawBuffer(s.cfa)).writeTo(grad);
    auto program = s.passes.useProgram<demosaicp12quad>();
    program.setVar(demosaicp12quad::GRADSIZE, s.settings.quadGradSize);
    program.setVar(demosaicp12quad::NOISEO, s.settings.noiseO);
    program.setVar(demosaicp12quad::NOISES, s.settings.noiseS);
    program.bindInputs(demosaicp12quad::RawBuffer(s.cfa), demosaicp12quad::GradBuffer(grad)).writeTo(green);
    s.passes.useProgram<demosaicp2quad>()
        .bindInputs(demosaicp2quad::RawBuffer(s.cfa), demosaicp2quad::GreenBuffer(green))
        .writeTo(s.rgb);
}

PHOTON_NODE(DemosaicQuad, ());
} // namespace photon::post
