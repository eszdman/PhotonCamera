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
#include "mask_quad.hpp"
#include "mask_rgb.hpp"
#include "accum_rgb.hpp"
#include "tofloat_rgb0.hpp"
#include "tofloat_rgb1.hpp"
#include "dilate.hpp"
#include "accum_bayer.hpp"
#include "accum_quad.hpp"
#include "tofloat_bayer0.hpp"
#include "tofloat_bayer1.hpp"
#include "tofloat_quad0.hpp"
#include "tofloat_quad1.hpp"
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

template <class Pass, bool reconstruct>
void calibrate(PostState& s, const BayerSettings& raw, Rgba gainMap, const Color& chroma, Size offset) {
    auto program = s.passes.useProgram<Pass>();
    program.setVar(Pass::RawInvSize, {1.f / s.image.x, 1.f / s.image.y});
    program.setVar(Pass::CfaPattern, raw.cfaPattern);
    program.setVar(Pass::whitePoint, s.settings.whitePoint);
    program.setVar(Pass::OFFSET, offset);
    if constexpr (reconstruct) {
        program.setVar(Pass::RawSize, s.image);
        program.setVar(Pass::HLCLIP, .987f * raw.hlClip);
        program.setVar(Pass::Chrominance, chroma);
    }
    if constexpr (reconstruct) {
        for (float wp : s.settings.whitePoint)
            if (wp > 0 && wp < 1) s.rawClipLevel = std::max(s.rawClipLevel, 1.f / wp);
    }
    auto calibrated = s.scalar(s.image);
    program.bindInputs(Pass::InputBuffer(s.cfa), Pass::GainMap(gainMap)).writeTo(calibrated);
    s.cfa = calibrated;
}
} // namespace

void Bayer2Float::run(PostState& s) {
    auto gains = s.gpu.tensorT(settings_.gainMap);
    s.upload({gains});
    Rgba map{gains, settings_.mapSize};
    s.gainMap = map;
    if (s.settings.demosaicing == Demosaicing::mergedRgb) {
        auto chroma = opposedHighlights<mask_rgb, accum_rgb>(s, settings_, s.rgb);
        auto out = s.nextRgb();
        if (chroma) {
            auto program = s.passes.useProgram<tofloat_rgb1>();
            program.setVar(tofloat_rgb1::CfaPattern, settings_.cfaPattern);
            program.setVar(tofloat_rgb1::RawInvSize, {1.f / s.image.x, 1.f / s.image.y});
            program.setVar(tofloat_rgb1::OFFSET, offset_);
            program.setVar(tofloat_rgb1::HLCLIP, .987f * settings_.hlClip);
            program.setVar(tofloat_rgb1::Chrominance, *chroma);
            program.bindInputs(tofloat_rgb1::InputBuffer(s.rgb), tofloat_rgb1::GainMap(map)).writeTo(out);
        } else {
            auto program = s.passes.useProgram<tofloat_rgb0>();
            program.setVar(tofloat_rgb0::CfaPattern, settings_.cfaPattern);
            program.setVar(tofloat_rgb0::RawInvSize, {1.f / s.image.x, 1.f / s.image.y});
            program.setVar(tofloat_rgb0::OFFSET, offset_);
            program.bindInputs(tofloat_rgb0::InputBuffer(s.rgb), tofloat_rgb0::GainMap(map)).writeTo(out);
        }
        s.rgb = out;
    } else if (s.settings.demosaicing == Demosaicing::quad) {
        auto chroma = opposedHighlights<mask_quad, accum_quad>(s, settings_, s.cfa);
        if (chroma)
            calibrate<tofloat_quad1, true>(s, settings_, map, *chroma, offset_);
        else
            calibrate<tofloat_quad0, false>(s, settings_, map, {}, offset_);
    } else {
        auto chroma = opposedHighlights<mask_bayer, accum_bayer>(s, settings_, s.cfa);
        if (chroma)
            calibrate<tofloat_bayer1, true>(s, settings_, map, *chroma, offset_);
        else
            calibrate<tofloat_bayer0, false>(s, settings_, map, {}, offset_);
    }
}
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
