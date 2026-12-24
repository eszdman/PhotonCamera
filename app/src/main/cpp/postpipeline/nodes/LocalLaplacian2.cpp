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

    enum class Algorithm {
        original TUNABLE_VALUE("0") TUNABLE_LABEL("Classic"),
        vv TUNABLE_VALUE("1") TUNABLE_LABEL("Low Halo + Color Protection"),
        exact TUNABLE_VALUE("2") TUNABLE_LABEL("Low Halo"),
        color TUNABLE_VALUE("3") TUNABLE_LABEL("Classic + Color Protection")
    };
    TUNABLE_OPTION("LLF", "LLF Mode",
                   "Low Halo reduces halos at a processing cost. Color Protection limits shadow color noise and clipping.")
    Algorithm algorithm = Algorithm::original;

    TUNABLE("LLF", "Exact Radius Full-res", "Full-resolution window radius for Low Halo modes", 1, 4, 1)
    int exactRadiusFull = 2;

    TUNABLE("LLF", "Exact Radius Lower Levels", "Downsampled window radius for Low Halo modes", 1, 4, 1)
    int exactRadiusLower = 4;

    TUNABLE("LLF", "Chroma Gain Cap", "Limit color amplification when brightening with Color Protection", 1.f, 8.f, .1f)
    float chromaGainCap = 4.f;

    TUNABLE("LLF", "Chroma Fade Luma", "With Color Protection, fade color amplification below this luminance",
            .001f, .1f, .001f)
    float chromaFadeLuma = .02f;

    TUNABLE("LLF", "Detail",
            "Local contrast amplification near the local average; 0 is neutral",
            -1.0f, 4.0f, 0.01f)
    float detail = 0.20f;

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
#include "llf_luma.hpp"
#include "exact_luma.hpp"
#include "exact_rgb.hpp"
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
SampledR32f remapLut(PostState& s, const settings::LocalLaplacian2& t) {
    const float sigma = std::clamp(t.midtone, .001f, 1.f);
    std::vector<float> values(samples * anchors);
    for (int k = 0; k < anchors; ++k) {
        float anchor = (k + .5f) / anchors;
        for (int i = 0; i < samples; ++i) {
            float c = float(i) / (samples - 1) - anchor;
            float slope = c > 0 ? t.shadows : t.highlights;
            float d = std::abs(c), w = std::min(d / (2 * sigma), 1.f);
            float v = d > 2 * sigma ? sigma + slope * (d - sigma)
                                    : sigma * 2 * (1 - w) * w + w * w * (sigma + sigma * slope);
            v = anchor + (c > 0 ? v : -v) + t.detail * c * std::exp(-c * c / (2 * sigma * sigma / 3));
            values[k * samples + i] = v;
        }
    }
    return s.uploadSampledR32f(values, {samples, anchors});
}

template <class Pass, Format F> PackedScalar down(PostState& s, Plane<F> input) {
    auto out = s.packedScalar({(input.size.x + 1) / 2, (input.size.y + 1) / 2});
    FramePasses::Program<Pass> program({s.passes});
    program.setVar(Pass::inputSize, input.size);
    program.bindInputs(Pass::InputBuffer(input)).writeTo(out);
    return out;
}
using Settings = settings::LocalLaplacian2;
using Algorithm = Settings::Algorithm;

template <class Params> void setColor(Params& params, const Settings& t) {
    params.preserveLuma = t.algorithm == Algorithm::vv || t.algorithm == Algorithm::color;
    params.chromaGainCap = std::clamp(t.chromaGainCap, 1.f, 8.f);
    params.chromaFadeLuma = std::clamp(t.chromaFadeLuma, .001f, .1f);
}

template <class Pass, Format F>
void reconstruct(PostState& s, Plane<F> fine, PackedScalar coarse, PackedScalar previous, const SampledR32f& lut,
                 const Settings& t, Plane<F> out) {
    typename Pass::Parameters params;
    params.coarseSize = coarse.size;
    params.lutTexel = 1.f / lut.size.x;
    if constexpr (F == Format::rgba16f) setColor(params, t);
    s.passes.dispatch(params, Pass::FineBuffer(fine), Pass::CoarseBuffer(coarse), Pass::ReconstructedBuffer(previous),
                      Pass::RemapLut(lut), Pass::Output(out));
}

template <class Pass, Format F>
void reconstructExact(PostState& s, PackedScalar fine, PackedScalar coarse, PackedScalar previous, bool deltaIn,
                      const Settings& t, Plane<F> out) {
    typename Pass::Parameters params;
    params.deltaIn = deltaIn;
    params.radius = std::clamp(F == Format::rgba16f ? t.exactRadiusFull : t.exactRadiusLower, 1, 4);
    params.sigma = std::clamp(t.midtone, .001f, 1.f);
    params.highlights = t.highlights;
    params.shadows = t.shadows;
    params.detail = t.detail;
    if constexpr (F == Format::rgba16f) {
        setColor(params, t);
        s.passes.dispatch(params, Pass::FineBuffer(fine), Pass::CoarseBuffer(coarse), Pass::ReconstructedBuffer(previous),
                          Pass::Source(s.rgb), Pass::Output(out));
    } else {
        s.passes.dispatch(params, Pass::FineBuffer(fine), Pass::CoarseBuffer(coarse), Pass::ReconstructedBuffer(previous),
                          Pass::Output(out));
    }
}
} // namespace

void LocalLaplacian2::run(PostState& s) {
    if (s.image.x < 8 || s.image.y < 8) return;
    const auto& t = display.localContrast;
    const bool exact = t.algorithm == Algorithm::vv || t.algorithm == Algorithm::exact;
    auto lut = remapLut(s, t);
    std::vector<PackedScalar> gaussian{down<down_rgb>(s, s.rgb)};
    while (gaussian.size() < maxLevels && std::max(gaussian.back().size.x, gaussian.back().size.y) > 2)
        gaussian.push_back(down<down_luma>(s, gaussian.back()));

    int last = int(gaussian.size()) - 1, start = 0;
    while (start < last - 1 && std::max(gaussian[start].size.x, gaussian[start].size.y) > 64) ++start;
    // Coarse levels pack four consecutive remap anchors at the same pixel, not four pixels.
    static_assert(anchors % 4 == 0);
    auto packedPlane = [&](Size size) { return s.rgba({(anchors / 4) * size.x, size.y}); };
    std::vector<Rgba> packed(gaussian.size());
    packed[start] = packedPlane(gaussian[start].size);
    auto program = s.passes.useProgram<remap_packed>();
    program.setVar(remap_packed::columnSize, gaussian[start].size);
    program.setVar(remap_packed::lutTexel, 1.f / lut.size.x);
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
        auto out = s.packedScalar(gaussian[i].size);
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
        auto out = s.packedScalar(gaussian[i].size);
        if (exact)
            reconstructExact<exact_luma>(s, gaussian[i], gaussian[i + 1], current, i + 1 < start, t, out);
        else
            reconstruct<recon_luma>(s, gaussian[i], gaussian[i + 1], current, lut, t, out);
        current = out;
    }
    auto out = s.nextRgb();
    if (exact) {
        auto luma = s.packedScalar(s.image);
        s.passes.useProgram<llf_luma>().bindInputs(llf_luma::FineBuffer(s.rgb)).writeTo(luma);
        reconstructExact<exact_rgb>(s, luma, gaussian.front(), current, start > 0, t, out);
    } else {
        reconstruct<recon_rgb>(s, s.rgb, gaussian.front(), current, lut, t, out);
    }
    s.rgb = out;
}

PHOTON_NODE(LocalLaplacian2, (const DisplaySettings&));
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
