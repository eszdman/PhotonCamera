//
// Created by eszdman on 21.11.2026.
//

#include "postpipeline/PostGraph.hpp"
#include "nodes/PostNodes.hpp"
#include "bicubic.hpp"
#include "scene_luma.hpp"
#include <utility>

namespace photon::post {
using namespace shaders;

namespace {
class CaptureSceneLuma final : public PostNode {
  public:
    CaptureSceneLuma(Size target, const DisplaySettings& display, const ToneSettings& tone)
        : target_(target), display_(display), tone_(tone) {}
    void run(PostState&) override;

  private:
    Size target_;
    const DisplaySettings& display_;
    const ToneSettings& tone_;
};
} // namespace

void CaptureSceneLuma::run(PostState& s) {
    auto input = s.rgb;
    if (target_.x != s.captureSize.x || target_.y != s.captureSize.y) {
        auto expanded = s.rgba(target_);
        auto program = s.passes.useProgram<bicubic>();
        program.setVar(bicubic::size, target_);
        program.bindInputs(bicubic::InputBuffer(input)).writeTo(expanded);
        input = expanded;
    }
    Size oriented = target_;
    if (display_.rotationDegrees % 180) std::swap(oriented.x, oriented.y);
    s.sceneLuma = s.packedScalar(oriented);
    auto program = s.passes.useProgram<scene_luma>();
    program.setVar(scene_luma::rotate, (4 - display_.rotationDegrees / 90) % 4);
    program.setVar(scene_luma::mirror, int(display_.mirror));
    program.setVar(scene_luma::rawSize, s.image);
    program.setVar(scene_luma::cropSize, s.captureSize);
    program.setVar(scene_luma::uLinFullSize, oriented);
    program.setVar(scene_luma::uLinGridSize, oriented);
    program.setVar(scene_luma::uInFull, input.size);
    program.setVar(scene_luma::OUTPUT_P3, tone_.displayP3 ? 1 : 0);
    program.setVar(scene_luma::sensorToIntermediate,
                   ToneNode::shaderMatrix(tone_.sensorToIntermediate));
    program.setVar(scene_luma::intermediateToDisplay,
                   ToneNode::shaderMatrix(tone_.intermediateToSRGB));
    program.setVar(scene_luma::neutralPoint, s.settings.whitePoint);
    program.bindInputs(scene_luma::InputBuffer(input), scene_luma::GainMap(s.gainMap)).writeTo(s.sceneLuma);
}

PHOTON_NODE(CaptureSceneLuma, (Size, const DisplaySettings&, const ToneSettings&));
} // namespace photon::post
