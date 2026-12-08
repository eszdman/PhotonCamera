//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_LOCALLAPLACIAN2_SETTINGS
#define PHOTON_POST_LOCALLAPLACIAN2_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct LocalLaplacian2 {
    TUNABLE_OPTION("LLF", "Enable", "Enable Local Laplacian Filter")
    bool enabled = true;

    TUNABLE("LLF", "Detail",
            "Local contrast amplification near the local average; 0 is neutral",
            -1.0f, 1.0f, 0.01f)
    float detail = 0.2f;

    TUNABLE("LLF", "Highlights",
            "Slope for details darker than the local average; below 1 compresses",
            0.0f, 2.0f, 0.05f)
    float highlights = 0.0f;

    TUNABLE("LLF", "Shadows",
            "Slope for details brighter than the local average; below 1 compresses",
            0.0f, 2.0f, 0.05f)
    float shadows = 0.0f;

    TUNABLE("LLF", "Mid-tone Range",
            "Width of the tone band around the local average treated as mid-tones; highlights/shadows act only outside 2x this width. 0.5 spans the whole tonal range",
            0.001f, 1.0f, 0.01f)
    float midtone = 0.5f;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "PostNodes.hpp"
#include "down_rgb.hpp"
#include "down_luma.hpp"
#include "remap_packed.hpp"
#include "reduce_packed.hpp"
#include "coarse_recon.hpp"
#include "recon_luma.hpp"
#include "recon_rgb.hpp"
#include "halfConvert.h"
#include <algorithm>
#include <cmath>

namespace photon::post {
using namespace shaders;
namespace {
class LocalLaplacian2 final : public DisplayNode {
    using DisplayNode::DisplayNode;
    void run(PostState&) override;
};

constexpr int anchors = 24, samples = 512, maxLevels = 12;
SampledR16f remapLut(PostState& s, const settings::LocalLaplacian2& t) {
    const float sigma = std::clamp(t.midtone, .001f, 1.f);
    std::vector<uint16_t> values(samples * anchors);
    for (int k = 0; k < anchors; ++k) {
        float anchor = (k + .5f) / anchors;
        for (int i = 0; i < samples; ++i) {
            float c = float(i) / (samples - 1) - anchor;
            float slope = c > 0 ? t.shadows : t.highlights;
            float d = std::abs(c), w = std::min(d / (2 * sigma), 1.f);
            float v = d > 2 * sigma ? sigma + slope * (d - sigma)
                                    : sigma * 2 * (1 - w) * w + w * w * (sigma + sigma * slope);
            v = anchor + (c > 0 ? v : -v) + t.detail * c * std::exp(-c * c / (2 * sigma * sigma / 3));
            values[k * samples + i] = f32ToF16(v);
        }
    }
    return s.uploadLinearR16f(values, {samples, anchors});
}

template <class Pass, Format F> Scalar down(PostState& s, Plane<F> input) {
    auto out = s.scalar({(input.size.x + 1) / 2, (input.size.y + 1) / 2});
    FramePasses::Program<Pass> program({s.passes});
    program.setVar(Pass::inputSize, input.size);
    program.bindInputs(Pass::InputBuffer(input)).writeTo(out);
    return out;
}
template <class Pass, Format F>
void reconstruct(PostState& s, Plane<F> fine, Scalar coarse, Scalar previous, const SampledR16f& lut, Plane<F> out) {
    FramePasses::Program<Pass> program({s.passes});
    program.setVar(Pass::coarseSize, coarse.size);
    program
        .bindInputs(Pass::FineBuffer(fine), Pass::CoarseBuffer(coarse), Pass::ReconstructedBuffer(previous),
                    Pass::RemapLut(lut))
        .writeTo(out);
}
} // namespace

void LocalLaplacian2::run(PostState& s) {
    if (s.image.x < 8 || s.image.y < 8) return;
    auto lut = remapLut(s, display.localContrast);
    std::vector<Scalar> gaussian{down<down_rgb>(s, s.rgb)};
    while (gaussian.size() < maxLevels && std::max(gaussian.back().size.x, gaussian.back().size.y) > 2)
        gaussian.push_back(down<down_luma>(s, gaussian.back()));

    int last = int(gaussian.size()) - 1, start = 0;
    while (start < last - 1 && std::max(gaussian[start].size.x, gaussian[start].size.y) > 64) ++start;
    auto packedPlane = [&](Size size) { return s.scalar({anchors * size.x, size.y}); };
    std::vector<Scalar> packed(gaussian.size());
    packed[start] = packedPlane(gaussian[start].size);
    auto program = s.passes.useProgram<remap_packed>();
    program.setVar(remap_packed::columnSize, gaussian[start].size);
    program.bindInputs(remap_packed::InputBuffer(gaussian[start]), remap_packed::RemapLut(lut))
        .writeTo(packed[start]);
    for (int i = start + 1; i <= last; ++i) {
        packed[i] = packedPlane(gaussian[i].size);
        auto program = s.passes.useProgram<reduce_packed>();
        program.setVar(reduce_packed::inSize, gaussian[i - 1].size);
        program.bindInputs(reduce_packed::InputBuffer(packed[i - 1])).writeTo(packed[i]);
    }

    auto current = gaussian[last];
    for (int i = last - 1; i >= start; --i) {
        auto out = s.scalar(gaussian[i].size);
        auto program = s.passes.useProgram<coarse_recon>();
        program.setVar(coarse_recon::fineSize, gaussian[i].size);
        program.setVar(coarse_recon::coarseSize, gaussian[i + 1].size);
        program
            .bindInputs(coarse_recon::PrevRecon(current), coarse_recon::PackedFine(packed[i]),
                        coarse_recon::PackedCoarse(packed[i + 1]), coarse_recon::FineBuffer(gaussian[i]))
            .writeTo(out);
        current = out;
    }
    for (int i = start - 1; i >= 0; --i) {
        auto out = s.scalar(gaussian[i].size);
        reconstruct<recon_luma>(s, gaussian[i], gaussian[i + 1], current, lut, out);
        current = out;
    }
    if (s.fuseLaplacian) {
        // The finest reconstruction is pointwise over frozen levels, so its
        // bands can be rendered on demand inside the tiled tail. Keeping s.rgb
        // as the fine pyramid input avoids the last full-frame RGB allocation.
        s.laplacian = {s.rgb, gaussian.front(), current, lut, gaussian.front().size, true};
        return;
    }
    auto out = s.nextRgb();
    reconstruct<recon_rgb>(s, s.rgb, gaussian.front(), current, lut, out);
    s.rgb = out;
}

PHOTON_NODE(LocalLaplacian2, (const DisplaySettings&));
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
