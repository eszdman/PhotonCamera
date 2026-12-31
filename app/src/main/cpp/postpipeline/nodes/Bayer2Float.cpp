//
// Created by eszdman on 21.11.2026.
//

#ifndef PHOTON_POST_BAYER2FLOAT_SETTINGS
#define PHOTON_POST_BAYER2FLOAT_SETTINGS
#include "framework/tuning/Annotations.hpp"

namespace photon::post::settings {
struct Bayer2Float {
    // Retain the existing preference key so a saved opt-out remains effective.
    TUNABLE_OPTION("Bayer2Float", "Recover Highlights",
            "Recover clipped Bayer samples with Constrained; use Opposed for Quad Bayer and merged RGB")
    bool hlInpaintOpposed = true;

    TUNABLE("Bayer2Float", "Highlight Clip", "Sensor clipping level before white balance for Bayer; threshold scale for Opposed", 0.1f, 4.0f, 0.1f)
    float hlClip = 0.9f;
};
} // namespace photon::post::settings
#endif

#ifndef PHOTON_DISCOVER_TUNABLES
#include "postpipeline/PostGraph.hpp"
#include "hl_tiles.hpp"
#include "hl_context.hpp"
#include "hl_box.hpp"
#include "hl_finish.hpp"
#include "mask_bayer.hpp"
#include "mask_rgb.hpp"
#include "accum_rgb.hpp"
#include "tofloat_rgb.hpp"
#include "dilate.hpp"
#include "accum_bayer.hpp"
#include "tofloat_bayer.hpp"
#include <algorithm>
#include <optional>

namespace photon::post {
using namespace shaders;
namespace {
class Bayer2Float final : public PostNode {
  public:
    Bayer2Float(const BayerSettings& settings, Size offset) : settings_(settings), offset_(offset) {}

  private:
    const BayerSettings& settings_;
    Size offset_;
    void run(PostState&) override;
};

using Color = std::array<float, 3>;

// Keep the original plane and all scratch in the current post batch. Unlike Opposed,
// this path does not read back a clip count or per-row statistics.
void constrainedHighlights(PostState& s, const BayerSettings& raw, Size offset) {
    const Size tiles{(s.image.x + 7) / 8, (s.image.y + 7) / 8};
    // Keep the decoder's 2x2 groups aligned to the physical sensor. An odd crop
    // is applied when storing rows, not by pairing sites from different quads.
    const Size parity{offset.x & 1, offset.y & 1};
    const Size shift{raw.cfaPattern % 2 - offset.x + parity.x, raw.cfaPattern / 2 - offset.y + parity.y};
    auto configure = [&](auto& p) {
        p.SourceShift = shift;
        p.Rail = std::clamp(raw.hlClip, .1f, 4.f);
    };
    const auto field = s.rgba(tiles), region = s.rgba(tiles);
    const auto fieldTmp = s.rgba(tiles), regionTmp = s.rgba(tiles);
    hl_tiles::Parameters t;
    configure(t);
    auto seed = s.passes.useProgram<hl_tiles>(tiles);
    seed.setVars(t);
    seed.bindInputs(hl_tiles::InputBuffer(s.mergedBayer))
        .writeTo(hl_tiles::FieldOut(field), hl_tiles::RegionOut(region));

    // Two 7x7 box filters on the context; one 37x37 Gaussian on the shoulder.
    for (bool vertical : {false, true}) {
        hl_context::Parameters p;
        p.Delta = vertical ? Size{0, 1} : Size{1, 0};
        auto pass = s.passes.useProgram<hl_context>(tiles);
        pass.setVars(p);
        pass.bindInputs(hl_context::Field(vertical ? fieldTmp : field), hl_context::Region(vertical ? regionTmp : region))
            .writeTo(hl_context::FieldOut(vertical ? field : fieldTmp), hl_context::RegionOut(vertical ? region : regionTmp));
    }
    for (bool vertical : {false, true}) {
        hl_box::Parameters p;
        p.Delta = vertical ? Size{0, 1} : Size{1, 0};
        auto pass = s.passes.useProgram<hl_box>(tiles);
        pass.setVars(p);
        pass.bindInputs(hl_box::Field(vertical ? fieldTmp : field)).writeTo(hl_box::FieldOut(vertical ? field : fieldTmp));
    }

    hl_finish::Parameters p;
    configure(p);
    p.Parity = parity;
    const auto& wp = s.settings.whitePoint;
    p.WhitePoint = {wp[0], wp[1], wp[1], wp[2]};
    for (float& v : p.WhitePoint) {
        if (!(v > 0.f)) v = 1.f;
        s.rawClipLevel = std::max(s.rawClipLevel, 1.f / v);
    }
    // One invocation writes two adjacent RGGB quads in the existing packed-row format.
    auto finish = s.passes.useProgram<hl_finish>({packedExtent(s.image).x, s.image.y / 2 + parity.y});
    finish.setVars(p);
    s.cfa = s.packedScalar(s.image);
    finish.bindInputs(hl_finish::InputBuffer(s.mergedBayer), hl_finish::Field(field), hl_finish::Region(region),
                      hl_finish::GainMap(s.gainMap)).writeTo(hl_finish::Calibrated(s.cfa));
    s.mergedBayer = {};
}

template <class Mask, class Accum, Format F>
std::optional<Color> opposedHighlights(PostState& s, const BayerSettings& raw, Plane<F> input) {
    Size grid{s.image.x / 3, s.image.y / 3};
    if (!raw.hlInpaintOpposed || raw.cfaPattern == 4 || grid.x < 8 || grid.y < 8) return {};
    float clip = .987f * raw.hlClip;
    auto mask = s.uintImage(grid);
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
    FramePasses::GridProgram<Mask> maskProgram({s.passes, grid});
    maskProgram.setVars(m);
    maskProgram.bindInputs(Mask::u_raw(input)).writeTo(Mask::MaskOut(mask), Mask::ClipCount({count, {1, 1}}));
    s.download({count});
    if (count->data()[0] == 0) return {};

    auto dilated = s.uintImage(grid);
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
    FramePasses::GridProgram<Accum> accumProgram({s.passes, {64, s.image.y}});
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

void Bayer2Float::run(PostState& s) {
    Rgba map{s.uploadHalf(settings_.gainMap.data(), settings_.mapSize, 4), settings_.mapSize};
    s.gainMap = map;
    const auto method = s.settings.demosaicing;
    if (settings_.hlInpaintOpposed && settings_.cfaPattern >= 0 && settings_.cfaPattern < 4 &&
        (usesBayerTiles(method) || method == Demosaicing::legacy)) {
        constrainedHighlights(s, settings_, offset_);
        return;
    }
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
        auto chroma = opposedHighlights<mask_bayer, accum_bayer>(s, settings_, s.mergedBayer);
        tofloat_bayer::Parameters params;
        configure(params, chroma);
        params.QuadBayer = s.settings.demosaicing == Demosaicing::quad;
        params.RawSize = s.image;
        params.whitePoint = s.settings.whitePoint;
        if (chroma) {
            for (float wp : s.settings.whitePoint)
                if (wp > 0 && wp < 1) s.rawClipLevel = std::max(s.rawClipLevel, 1.f / wp);
        }
        auto calibrated = s.packedScalar(s.image);
        auto program = s.passes.useProgram<tofloat_bayer>();
        program.setVars(params);
        program.bindInputs(tofloat_bayer::InputBuffer(s.mergedBayer), tofloat_bayer::GainMap(map)).writeTo(calibrated);
        s.cfa = calibrated;
        s.mergedBayer = {};
    }
}

PHOTON_NODE(Bayer2Float, (const BayerSettings&, Size));
} // namespace photon::post
#endif // PHOTON_DISCOVER_TUNABLES
