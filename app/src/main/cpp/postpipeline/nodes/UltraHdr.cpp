//
// Created by eszdman on 21.11.2026.
//

#include "PostNodes.hpp"
#include "bicubic.hpp"
#include "scene_luma.hpp"
#include "gainmap_histogram.hpp"
#include "hdr_gainmap.hpp"
#include <cmath>
#include <numeric>

namespace photon::post {
using namespace shaders;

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
    s.sceneLuma = s.scalar(oriented);
    auto program = s.passes.useProgram<scene_luma>();
    program.setVar(scene_luma::rotate, (4 - display_.rotationDegrees / 90) % 4);
    program.setVar(scene_luma::mirror, int(display_.mirror));
    program.setVar(scene_luma::rawSize, s.image);
    program.setVar(scene_luma::cropSize, s.captureSize);
    program.setVar(scene_luma::uLinFullSize, oriented);
    program.setVar(scene_luma::uLinGridSize, oriented);
    program.setVar(scene_luma::uInFull, input.size);
    program.bindInputs(scene_luma::InputBuffer(input), scene_luma::GainMap(s.gainMap)).writeTo(s.sceneLuma);
}

namespace {
float median(const uint32_t* bins) {
    auto total = std::accumulate(bins, bins + 256, uint64_t(0));
    if (!total) return 0;
    auto left = total / 2;
    for (int i = 255; i >= 0; --i) {
        if (left < bins[i]) return float((i + 1 - double(left) / bins[i]) / 255.);
        left -= bins[i];
    }
    return 1;
}
} // namespace
void RenderGainMap::run(PostState& s) {
    if (!(scale_ > 0) || !std::isfinite(scale_)) throw std::invalid_argument("Invalid HDR gain map scale");
    auto program = s.passes.useProgram<hdr_gainmap>();
    if (tone_.mode == ToneMode::sky) {
        float gain = std::max(1.f, s.displayGain);
        program.setVar(hdr_gainmap::uAnchor,
                       gain / std::clamp(tone_.sky.headroomScale * gain, 1.f, tone_.sky.sceneWhiteMax));
    } else {
        auto counts = s.gpu.tensorT(std::vector<uint32_t>(512));
        s.upload({counts});
        auto histogram = s.passes.useProgram<gainmap_histogram>(base_.size);
        histogram.bindInputs(gainmap_histogram::Base(base_), gainmap_histogram::Scene(s.sceneLuma))
            .writeTo(gainmap_histogram::Medians({counts, {256, 2}}));
        s.download({counts});
        float mid = std::clamp(median(counts->data()), 0.f, 1.f);
        float linear = mid <= .04045f ? mid / 12.92f : std::pow((mid + .055f) / 1.055f, 2.4f);
        program.setVar(hdr_gainmap::uAnchor, linear / std::max(.0001f, median(counts->data() + 256)));
    }
    program.setVar(hdr_gainmap::uScale, scale_);
    program.setVar(hdr_gainmap::uDown, 1);
    program.setVar(hdr_gainmap::uEps, 1.f / 64);
    auto output = s.gpu.tensorT<uint32_t>(size_t(base_.size.x) * base_.size.y);
    program.bindInputs(hdr_gainmap::InputBuffer(base_), hdr_gainmap::LBuffer(s.sceneLuma))
        .writeTo(Sdr{output, base_.size});
    s.download({output});
    output_ = {base_.size, output->vector()};
}
} // namespace photon::post
