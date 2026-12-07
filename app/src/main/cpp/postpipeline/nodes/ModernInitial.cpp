//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_MODERNINITIAL_SETTINGS
#define PHOTON_POST_MODERNINITIAL_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct ModernInitial {
    TUNABLE("Color & Tone", "Highlight Range",
            "Reinhard white point scale over the lens-shading gain map; higher = later highlight rolloff",
            1.0f, 4.0f, 0.01)
    float highlightRange = 1.0f;

    TUNABLE("Color & Tone", "Base Contrast",
            "Extra S-curve on top of the contrast slider; 0 (default) keeps the raw-editor linear match",
            0.0f, 1.0f, 0.01)
    float baseContrast = 0.0f;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "PostNodes.hpp"
#include "modern_0.hpp"
#include "modern_1.hpp"

namespace photon::post {
using namespace shaders;
namespace {
class ModernInitial final : public ToneNode {
    using ToneNode::ToneNode;
    template <class Shader> void render(PostState&);
    void run(PostState&) override;
};
} // namespace

template <class Shader> void ModernInitial::render(PostState& s) {
    typename Shader::Parameters p;
    colorTransform(p, s);
    p.adaptiveWhitePoint = s.adaptiveWhitePoint;
    p.SATURATION = s.settings.demosaicing == Demosaicing::monochrome ? 0 : tone.saturation;
    p.CONTRAST = tone.contrast;
    p.SHADOWS = tone.shadows;
    p.BASECONTRAST = tone.modern.baseContrast;
    p.HIGHLIGHTRANGE = tone.modern.highlightRange;
    auto out = s.nextRgb();
    p.intermediateToSRGB = shaderMatrix(tone.intermediateToSRGB);
    auto dispatch = [&](auto... profile) {
        FramePasses::Program<Shader> program({s.passes});
        program.setVars(p);
        program
            .bindInputs(Shader::InputBuffer(s.rgb), Shader::GainMap(s.gainMap), profile...,
                        Shader::ExposureCurve(s.exposureCurve))
            .writeTo(out);
    };
    if constexpr (Shader::Variant::USE_HSV)
        dispatch(Shader::HSVMap(uploadHsv(s)));
    else
        dispatch();
    s.rgb = out;
}
void ModernInitial::run(PostState& s) {
    if (tone.hsvMap.empty())
        render<modern_0>(s);
    else
        render<modern_1>(s);
}

PHOTON_NODE(ModernInitial, (const ToneSettings&));
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
