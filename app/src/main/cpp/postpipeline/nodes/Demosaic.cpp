//
// Created by eszdman on 21.11.2026.
//

#include "PostNodes.hpp"
#include "demosaicp1.hpp"
#include "demosaicp2.hpp"
#include "demosaicp0quad.hpp"
#include "demosaicp12quad.hpp"
#include "demosaicp2quad.hpp"
#include "monochrome.hpp"

namespace photon::post {
using namespace shaders;

void MonoDemosaic::run(PostState& s) {
    auto program = s.passes.useProgram<monochrome>();
    program.setVar(monochrome::blackLevel, s.settings.monoBlackLevel);
    program.bindInputs(monochrome::RawBuffer(s.cfa)).writeTo(s.rgb);
}

void Demosaic::run(PostState& s) {
    auto green = s.scalar(s.image);
    s.passes.useProgram<demosaicp1>().bindInputs(demosaicp1::RawBuffer(s.cfa)).writeTo(green);
    const auto& wp = s.settings.whitePoint;
    auto program = s.passes.useProgram<demosaicp2>();
    program.setVar(demosaicp2::neutral, {wp[0], wp[1], wp[1], wp[2]});
    program.bindInputs(demosaicp2::RawBuffer(s.cfa), demosaicp2::GreenBuffer(green)).writeTo(s.rgb);
}

void DemosaicQuad::run(PostState& s) {
    auto grad = s.rgba(s.image);
    auto green = s.scalar(s.image);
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
} // namespace photon::post
