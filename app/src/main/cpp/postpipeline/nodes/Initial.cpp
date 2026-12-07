//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_INITIAL_SETTINGS
#define PHOTON_POST_INITIAL_SETTINGS
#include "framework/tuning/Annotations.hpp"
#include "framework/tuning/FilePath.hpp"

namespace photon::post::settings {
struct Initial {
    TUNABLE("Color & Tone", "Gamma Coefficient", "", 1.0f, 3.0f, 0.01)
    float gammaKoefficientGenerator = 2.2f;

    TUNABLE("Color & Tone", "Gamma Model X1", "", -20.0f, 20.0f, 0.01)
    float gammax1 = 7.1896f;

    TUNABLE("Color & Tone", "Gamma Model X2", "", -100.0f, 100.0f, 0.01)
    float gammax2 = -50.8195f;

    TUNABLE("Color & Tone", "Gamma Model X3", "", -200.0f, 200.0f, 0.01)
    float gammax3 = 129.3564f;

    TUNABLE("Color & Tone", "Tonemap X1", "", -2.0f, 2.0f, 0.01)
    float tonemapx1 = 0.0f;

    TUNABLE("Color & Tone", "Tonemap X2", "", -5.0f, 5.0f, 0.01)
    float tonemapx2 = 2.125f;

    TUNABLE("Color & Tone", "Tonemap X3", "", -5.0f, 5.0f, 0.01)
    float tonemapx3 = -1.333f;

    TUNABLE("Color & Tone", "Saturation Const", "", 0, 3.0f, 0.01)
    float saturationConst = 1.0f;

    TUNABLE("Color & Tone", "Saturation Gauss", "", 0, 3.0f, 0.01)
    float saturationGauss = 1.5f;

    TUNABLE("Color & Tone", "Saturation Red", "", 0, 3.0f, 0.01)
    float saturationRed = 1.0f;

    TUNABLE("Color & Tone", "Epsilon", "", 0, 0.01f, 0.0001f)
    float eps = 0.0008f;

    TUNABLE("Color & Tone", "Highlight Softness",
            "Soft clamp knee for highlights; lower value rolls highlights off sooner",
            0.5f, 1.0f, 0.01f)
    float highlightSoftness = 0.8f;

    TUNABLE("Color & Tone", "Vignette Correction", "", 0, 2.0f, 0.01)
    float vignetteCorrection = 1.0f;

    TUNABLE("Color & Tone", "Tone Mix", "", 0, 1.0f, 0.01)
    float toneMix = 0.5f;

    TUNABLE("Color & Tone", "LTM Mix", "", 0, 1.0f, 0.01)
    float ltmMix = 0.0f;

    TUNABLE_FILE("Color & Tone", "LUT selector",
            "Select a square CLUT PNG or .cube LUT",
            512, 1000, 1728, 2744, 4096)
    photon::tuning::FilePath postlut;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "PostNodes.hpp"
#include "initial_00.hpp"
#include "initial_01.hpp"
#include "initial_10.hpp"
#include "initial_11.hpp"
#include <cmath>
#include <tuple>

namespace photon::post {
using namespace shaders;
namespace {
class Initial final : public ToneNode {
    using ToneNode::ToneNode;
    template <class Shader> void render(PostState&);
    void run(PostState&) override;
};
} // namespace

template <class Shader> void Initial::render(PostState& s) {
    typename Shader::Parameters p;
    colorTransform(p, s);
    const auto& t = tone.initial;
    p.u_fullSize = {float(s.captureSize.x), float(s.captureSize.y)};
    p.adaptiveWhitePoint = s.adaptiveWhitePoint;
    p.SATURATION = p.SATURATION2 = s.settings.demosaicing == Demosaicing::monochrome ? 0 : tone.saturation;
    p.CONTRAST = tone.contrast;
    p.SHADOWS = tone.shadows;
    p.NOISES = s.settings.noiseS;
    p.NOISEO = s.settings.noiseO;
    p.TONEMAPX1 = t.tonemapx1;
    p.TONEMAPX2 = t.tonemapx2;
    p.TONEMAPX3 = t.tonemapx3;
    p.SATURATIONRED = t.saturationRed;
    p.VIGNETTE = t.vignetteCorrection;
    p.LTMMIX = t.ltmMix;
    p.toneMapCoeffs = {-2 + 2 * t.toneMix, 3 - 3 * t.toneMix, t.toneMix, 0};
    p.UseColorCube = tone.colorCube.has_value();
    if (tone.colorCube) {
        p.CUBE0 = shaderMatrix((*tone.colorCube)[0]);
        p.CUBE1 = shaderMatrix((*tone.colorCube)[1]);
        p.CUBE2 = shaderMatrix((*tone.colorCube)[2]);
    } else
        p.intermediateToSRGB = shaderMatrix(tone.intermediateToSRGB);
    auto out = s.nextRgb();
    auto hsvInput = [&] {
        if constexpr (Shader::Variant::USE_HSV)
            return std::make_tuple(Shader::HSVMap(uploadHsv(s)));
        else
            return std::tuple<>{};
    };
    auto lutInput = [&] {
        if constexpr (Shader::Variant::POSTLUT) {
            const auto& image = tone.postLut;
            int tiles = int(.1 + std::cbrt(double(image.size.x)));
            if (tiles < 1 || tiles * tiles * tiles != image.size.x || image.size.x != image.size.y ||
                image.pixels.size() != uint64_t(image.size.x) * image.size.y ||
                image.pixels.size() > s.gpu.getDeviceProperties().limits.maxStorageBufferRange / 4)
                throw std::invalid_argument("Invalid tiled color LUT");
            p.POSTLUTSIZE = tiles * tiles;
            p.POSTLUTSIZETILES = tiles;
            auto tex = s.gpu.tensorT(image.pixels);
            s.upload({tex});
            return std::make_tuple(Shader::PostLut({tex, image.size}));
        } else
            return std::tuple<>{};
    };
    auto profiles = std::tuple_cat(hsvInput(), lutInput());
    std::apply(
        [&](auto... profile) {
            FramePasses::Program<Shader> program({s.passes});
            program.setVars(p);
            program
                .bindInputs(Shader::InputBuffer(s.rgb), Shader::ExposureCurve(s.exposureCurve),
                            Shader::GainMap(s.gainMap), profile...)
                .writeTo(out);
        },
        profiles);
    s.rgb = out;
}
void Initial::run(PostState& s) {
    unsigned mode =
        (!tone.hsvMap.empty() ? 2 : 0) | (!tone.postLut.pixels.empty() ? 1 : 0);
    using Render = void (Initial::*)(PostState&);
    static constexpr Render variants[] = {&Initial::render<initial_00>, &Initial::render<initial_01>,
                                          &Initial::render<initial_10>, &Initial::render<initial_11>};
    (this->*variants[mode])(s);
}

PHOTON_NODE(Initial, (const ToneSettings&));
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
