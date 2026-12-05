//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_BAYER2FLOAT_SETTINGS
#define PHOTON_POST_BAYER2FLOAT_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct Bayer2Float {
    TUNABLE_OPTION("Bayer2Float", "Inpaint Opposed Highlights",
            "Enable inpainting of opposed highlights to reconstruct chrominance")
    bool hlInpaintOpposed = true;

    TUNABLE("Bayer2Float", "Highlight Clip", "Scale of the highlight clip level for inpainting", 0.1f, 4.0f, 0.1f)
    float hlClip = 1.0f;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "PostNodes.hpp"
#include "mask_bayer.hpp"
#include "mask_rgb.hpp"
#include "accum_rgb.hpp"
#include "tofloat_rgb.hpp"
#include "dilate.hpp"
#include "accum_bayer.hpp"
#include "tofloat_bayer.hpp"
#include "kernel_impulse_bayer.hpp"
#include "tofloat_repaired.hpp"
#include "mask_repaired.hpp"
#include "accum_repaired.hpp"
#include <optional>

namespace photon::post {
using namespace shaders;
namespace {
using Color = std::array<float, 3>;
using Words = Plane<Format::words>;

template <class Mask, class Accum, Format F>
std::optional<Color> opposedHighlights(PostState& s, const BayerSettings& raw, Plane<F> input) {
    Size grid{s.image.x / 3, s.image.y / 3};
    if (!raw.hlInpaintOpposed || raw.cfaPattern == 4 || grid.x < 8 || grid.y < 8) return {};
    float clip = .987f * raw.hlClip;
    auto maskPlane = [&] {
        return Words{s.gpu.tensorT<uint32_t>(std::size_t(grid.x) * grid.y, kp::Memory::MemoryTypes::eStorage),
                     grid};
    };
    auto mask = maskPlane();
    auto count = s.gpu.tensorT(std::vector<uint32_t>{0});
    s.upload({count});
    typename Mask::Parameters m;
    m.u_size = s.image;
    m.u_msize = grid;
    m.CfaPattern = raw.cfaPattern;
    if constexpr (F != Format::rgba16f) m.QuadBayer = s.settings.demosaicing == Demosaicing::quad;
    auto wp = s.settings.whitePoint;
    if constexpr (F == Format::rgba16f) wp.fill(1.f);
    for (int c = 0; c < 3; ++c) {
        if (wp[c] <= 0) wp[c] = 1;
        m.u_clipthr[c] = clip * wp[c];
    }
    auto maskProgram = s.passes.useProgram<Mask>(grid);
    maskProgram.setVars(m);
    maskProgram.bindInputs(Mask::u_raw(input)).writeTo(Mask::MaskOut(mask), Mask::ClipCount({count, {1, 1}}));
    s.download({count});
    if (count->data()[0] == 0) return {};

    auto dilated = maskPlane();
    dilate::Parameters d;
    d.u_msize = grid;
    auto dilateProgram = s.passes.useProgram<dilate>(grid);
    dilateProgram.setVars(d);
    dilateProgram.bindInputs(dilate::MaskIn(mask)).writeTo(dilate::MaskDil(dilated));
    auto rows = s.gpu.tensorT<int32_t>(std::size_t(s.image.y) * 6);
    typename Accum::Parameters p;
    p.u_size = s.image;
    p.u_msize = grid;
    p.u_whitepoint = wp;
    p.u_loclip.fill(.2f * clip);
    p.u_clip = clip;
    p.CfaPattern = raw.cfaPattern;
    if constexpr (F != Format::rgba16f) p.QuadBayer = s.settings.demosaicing == Demosaicing::quad;
    auto accumProgram = s.passes.useProgram<Accum>({64, s.image.y});
    accumProgram.setVars(p);
    accumProgram.bindInputs(Accum::u_raw(input), Accum::Mask(dilated))
        .writeTo(Accum::RowSums({rows, {6, s.image.y}}));
    s.download({rows});
    Color chroma{};
    const int32_t* data = rows->data();
    for (int c = 0; c < 3; ++c) {
        int64_t sum = 0, samples = 0;
        for (int y = 0; y < s.image.y; ++y) {
            sum += data[y * 6 + c];
            samples += data[y * 6 + c + 3];
        }
        if (samples > 100) chroma[c] = float(double(sum) / 65536.0 / double(samples));
    }
    return chroma;
}

} // namespace

void KernelBayerRepair::run(PostState& s) {
    // A failed kernel inference falls back to ESD3D2 on the original Bayer.
    if (std::min(s.image.x, s.image.y) < 6 || !s.resolveKernelMap().memory) return;
    using Pass = shaders::kernel_impulse_bayer;
    auto repair = s.passes.useProgram<Pass>();
    repair.setVar(Pass::NoiseModel, {s.settings.noiseS, s.settings.noiseO});
    s.cfa = s.scalar(s.image);
    repair.bindInputs(Pass::InputBuffer(s.mergedBayer)).writeTo(s.cfa);
}

void Bayer2Float::run(PostState& s) {
    Rgba map{s.uploadHalf(settings_.gainMap.data(), settings_.mapSize, 4), settings_.mapSize};
    s.gainMap = map;
    auto configure = [&](auto& p, const std::optional<Color>& chroma) {
        p.CfaPattern = settings_.cfaPattern;
        p.RawInvSize = {1.f / s.image.x, 1.f / s.image.y};
        p.OFFSET = offset_;
        p.ReconstructHighlights = chroma.has_value();
        if (chroma) {
            p.HLCLIP = .987f * settings_.hlClip;
            p.Chrominance = *chroma;
        }
    };
    if (s.settings.demosaicing == Demosaicing::mergedRgb) {
        auto chroma = opposedHighlights<mask_rgb, accum_rgb>(s, settings_, s.rgb);
        tofloat_rgb::Parameters params;
        configure(params, chroma);
        auto out = s.nextRgb();
        auto program = s.passes.useProgram<tofloat_rgb>();
        program.setVars(params);
        program.bindInputs(tofloat_rgb::InputBuffer(s.rgb), tofloat_rgb::GainMap(map)).writeTo(out);
        s.rgb = out;
    } else {
        auto calibrate = [&](auto input, auto shader, auto mask, auto accum) {
            using Convert = decltype(shader);
            auto chroma = opposedHighlights<decltype(mask), decltype(accum)>(s, settings_, input);
            typename Convert::Parameters params;
            configure(params, chroma);
            params.QuadBayer = s.settings.demosaicing == Demosaicing::quad;
            params.RawSize = s.image;
            params.whitePoint = s.settings.whitePoint;
            if (chroma) {
                for (float wp : s.settings.whitePoint)
                    if (wp > 0 && wp < 1) s.rawClipLevel = std::max(s.rawClipLevel, 1.f / wp);
            }
            auto calibrated = s.scalar(s.image);
            auto program = s.passes.useProgram<Convert>();
            program.setVars(params);
            program.bindInputs(Convert::InputBuffer(input), Convert::GainMap(map)).writeTo(calibrated);
            s.cfa = calibrated;
        };
        if (s.cfa.memory)
            calibrate(s.cfa, tofloat_repaired{}, mask_repaired{}, accum_repaired{});
        else
            calibrate(s.mergedBayer, tofloat_bayer{}, mask_bayer{}, accum_bayer{});
        s.mergedBayer = {};
    }
}
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
