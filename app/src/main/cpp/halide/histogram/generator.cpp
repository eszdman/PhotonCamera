#include "Halide.h"

namespace {
using namespace Halide;

// All consumers scatter samples into the same channel-major reduction. Only
// the texel decoding and number of channels/bins differ. The partial
// histograms are private: no atomics or concurrent updates to a bin.
template<int PixelChannels, int Channels, bool Parallel, class Input, class Output, class Bin>
void count(Input& input, Output& output, Expr bins, Bin toBin) {
    input.dim(0).set_min(0).set_stride(1);
    input.dim(1).set_min(0);
    output.dim(0).set_bounds(0, bins).set_stride(1);
    output.dim(1).set_bounds(0, Channels).set_stride(bins);
    Expr width = input.dim(0).extent() / PixelChannels, rows = input.dim(1).extent();
    RDom sample(0, width, 0, rows, "sample");
    Var bin("bin"), channel("channel");
    output(bin, channel) = 0;
    Expr value = input(PixelChannels * sample.x + channel, sample.y);
    output(toBin(value, channel), channel) += 1;
    output.bound(channel, 0, Channels);
    if constexpr (Parallel) {
        RVar group("group"), row("row");
        Var stripe("stripe");
        // Avoid multiplying a large (up to 16K bins/channel) histogram by
        // hundreds of stripes. Small histograms prefer short, parallel strips.
        Expr stripeRows = select(bins <= 256, 8, max(8, (rows + 15) / 16));
        Stage scatter = output.update();
        scatter.split(sample.y, group, row, stripeRows, TailStrategy::GuardWithIf);
        Func partial = scatter.rfactor(group, stripe);
        partial.compute_root().parallel(stripe).vectorize(bin, 8, TailStrategy::GuardWithIf);
        partial.update().reorder(channel, sample.x, row, stripe).unroll(channel).parallel(stripe);
    } else {
        output.update().reorder(channel, sample.x, sample.y).unroll(channel);
    }
}

template<bool Parallel>
class ByteCounts : public Generator<ByteCounts<Parallel>> {
    using Base = Generator<ByteCounts<Parallel>>;
public:
    typename Base::template Input<Buffer<uint8_t>> input{"input", 2};
    typename Base::template Output<Buffer<int32_t>> output{"output", 2};
    void generate() {
        count<4, 3, Parallel>(input, output, 256, [](Expr v, Expr) { return v; });
    }
};

// Preserve the shader's float32 operation order before truncation. Exposure
// has already been scaled by (bins-1). A NaN carries no brightness; bin it at 0.
Expr quantize(Expr v, Expr scale, Expr offset, Expr bins) {
    Expr scaled = strict_float(v * scale + offset);
    return clamp(cast<int32_t>(clamp(select(is_nan(scaled), 0.f, scaled), 0.f,
                                     cast<float>(bins - 1))), 0, bins - 1);
}

template<bool Half>
class PostRgb : public Generator<PostRgb<Half>> {
    using Base = Generator<PostRgb<Half>>;
    using Element = std::conditional_t<Half, uint16_t, uint8_t>;
public:
    typename Base::template Input<Buffer<Element>> input{"input", 2};
    typename Base::template Input<int32_t> bins{"bins"};
    typename Base::template Input<float> red{"red"}, green{"green"}, blue{"blue"}, offset{"offset"};
    typename Base::template Output<Buffer<int32_t>> output{"output", 2};
    void generate() {
        count<4, 3, true>(input, output, bins, [&](Expr v, Expr c) {
            if constexpr (Half) v = cast<float>(reinterpret(Float(16), v));
            else v = strict_float(cast<float>(v) / 255.f);
            return quantize(v, select(c == 0, red, c == 1, green, blue), offset, bins);
        });
    }
};

// Small, already gathered linear RAW frames. Avoid waking a worker pool on
// every camera callback; RGB counters fit in L1 on a single core.
class Preview : public Generator<Preview> {
public:
    Input<Buffer<uint16_t>> input{"input", 2};
    Output<Buffer<int32_t>> output{"output", 2};
    void generate() {
        count<4, 3, false>(input, output, 256, [](Expr v, Expr) {
            // floor(half * 256) = (1024 + mantissa) * 2^(exponent - 17).
            // Subnormals land in bin zero. Avoid emulated FP16 conversion on
            // baseline Android targets; saturate at 1, map NaN/negative to 0.
            Expr bits = cast<int32_t>(v);
            Expr shift = max(17 - (bits >> 10), 0);
            Expr bin = ((bits & 1023) + 1024) >> shift;
            return select(bits > 0x7c00, 0, clamp(bin, 0, 255));
        });
    }
};

// Nonnegative finite half, including lens-corrected highlights above 1. Avoid
// emulated FP16 conversions on the baseline Android targets.
Expr previewHalf(Expr word) {
    Expr bits = cast<uint32_t>(word);
    return select(bits < 1024, cast<float>(bits) * 0x1p-24f,
                  reinterpret<float>((bits << 13) + cast<uint32_t>(112 << 23)));
}

// Post meters the chromatic-only lens correction, not the fully shaded RAW
// histogram shown on the HUD. No intermediate image or parallel reduction.
class PreviewMeter : public Generator<PreviewMeter> {
public:
    Input<Buffer<uint16_t>> input{"input", 2};
    Input<int32_t> bins{"bins"};
    Input<float> red{"red"}, green{"green"}, blue{"blue"};
    Output<Buffer<int32_t>> output{"output", 2};

    void generate() {
        input.dim(0).set_min(0).set_stride(1);
        input.dim(1).set_min(0);
        output.dim(0).set_bounds(0, bins).set_stride(1);
        output.dim(1).set_bounds(0, 3).set_stride(bins);
        Var bin("bin"), c("c");
        RDom p(0, input.dim(0).extent() / 4, 0, input.dim(1).extent(), "p");
        output(bin, c) = 0;
        Expr gain = max(1.f, previewHalf(input(4 * p.x + 3, p.y)));
        Expr v = previewHalf(input(4 * p.x + c, p.y));
        Expr scale = select(c == 0, red, c == 1, green, blue);
        Expr value = strict_float(v * scale / gain);
        output(clamp(cast<int>(value), 0, bins - 1), c) += 1;
        output.bound(c, 0, 3);
        output.update().reorder(c, p.x, p.y).unroll(c);
    }
};

// One serial, vectorized pass over the existing 320 x 240 sample. No second
// Bayer read, full-size image, demosaic, multiscale processing or worker pool.
class DevelopPreview : public Generator<DevelopPreview> {
    struct RGB { Expr r, g, b; };

    static Expr luma(const RGB& p) { return .299f * p.r + .587f * p.g + .114f * p.b; }
    static Expr low(const RGB& p) { return min(p.r, min(p.g, p.b)); }
    static Expr high(const RGB& p) { return max(p.r, max(p.g, p.b)); }
    static Expr pack(const RGB& p) {
        auto byte = [](Expr v) { return cast<uint32_t>(clamp(v * 255.f + .5f, 0.f, 255.f)); };
        return byte(p.r) | (byte(p.g) << 8) | (byte(p.b) << 16) | (cast<uint32_t>(255) << 24);
    }

    // Shader convSin. Initial's HSV saturation can take channels outside [0,1],
    // so fold them by cosine symmetry before the short odd sine polynomial.
    static RGB contrastSin(const RGB& p, Expr amount, bool fold) {
        auto curve = [&](Expr v) {
            Expr t = fold ? abs(v - 2.f * round(v * .5f)) : v;
            Expr a = (t - .5f) * 3.14159265359f, z = a * a;
            Expr s = a * (1.f + z * (-1.f/6 + z * (1.f/120 + z * (-1.f/5040 +
                      z * (1.f/362880 - z/39916800.f)))));
            return v + amount * (.5f + .5f * s - v);
        };
        return {curve(p.r), curve(p.g), curve(p.b)};
    }

public:
    Input<Buffer<uint16_t>> input{"input", 2};
    Input<Buffer<float>> transform{"transform", 2}; // 3 RGB rows + metering luma
    Input<Buffer<float>> gamma{"gamma", 2};
    Input<Buffer<float>> exposure{"exposure", 2};
    Input<Buffer<float>> params{"params", 2};
    Output<Buffer<uint32_t>> output{"output", 2};

    void generate() {
        Var x("x"), y("y");
        input.dim(0).set_bounds(0, 320 * 4);
        input.dim(1).set_bounds(0, 240).set_stride(320 * 4);
        transform.dim(0).set_bounds(0, 3);
        transform.dim(1).set_bounds(0, 4).set_stride(3);
        gamma.dim(0).set_bounds(0, 4096);
        gamma.dim(1).set_bounds(0, 1);
        exposure.dim(0).set_bounds(0, 1024);
        exposure.dim(1).set_bounds(0, 1);
        params.dim(0).set_bounds(0, 12);
        params.dim(1).set_bounds(0, 1);
        output.dim(0).set_bounds(0, 320);
        output.dim(1).set_bounds(0, 240).set_stride(320);
        Expr whitePoint = params(0, 0), saturation = params(1, 0);
        Expr contrast = params(2, 0), shadows = params(3, 0), toneMix = params(4, 0);
        Expr x1 = params(5, 0), x2 = params(6, 0), x3 = params(7, 0);
        Expr saturationRed = params(8, 0), highlightRange = params(9, 0), baseContrast = params(10, 0);
        Expr modern = params(11, 0) == 1.f, off = params(11, 0) == 2.f;
        auto channel = [&](int c) { return previewHalf(input(x * 4 + c, y)); };
        Expr lens = max(channel(3), 1.f);
        Expr invLens = 1.f / lens;
        // Match Bayer2Float's hard clip after chromatic lens correction and WB.
        // WB is folded into the matrix, so clip its input at the sensor neutral
        // point (1 / gain). A later RGB clamp cannot undo a clipped green site.
        RGB sensor{min(channel(0) * invLens, .299f / transform(0, 3)),
                   min(channel(1) * invLens, .587f / transform(1, 3)),
                   min(channel(2) * invLens, .114f / transform(2, 3))};
        RGB balanced{sensor.r * (transform(0, 3) / .299f), sensor.g * (transform(1, 3) / .587f),
                     sensor.b * (transform(2, 3) / .114f)};
        auto dot = [&](int row) {
            return sensor.r * transform(0, row) + sensor.g * transform(1, row) + sensor.b * transform(2, row);
        };
        // ExposureCurve uses normalized texture coordinates and clamped linear
        // filtering. The sRGB table instead stores the two exact endpoints.
        auto sample = [](auto& table, Expr pos, int last) {
            pos = clamp(pos, 0.f, float(last));
            Expr i = clamp(cast<int>(pos), 0, last - 1);
            Expr lo = table(i, 0);
            return lo + (pos - i) * (table(i + 1, 0) - lo);
        };
        Expr invWhite = 1.f / select(modern, max(whitePoint, 1.f), whitePoint);
        Expr br2 = dot(3) * invWhite;
        Expr scale = invWhite * sample(exposure, 1024.f * br2 - .5f, 1023) / (br2 + .001f);
        Expr gain = select(modern, max(lens * highlightRange, 1.f), lens);
        auto encode = [&](int c) {
            // WB already lives in the color matrix; the neutral point in the
            // post shader cancels the earlier WB, not this transform's WB.
            Expr v = clamp(dot(c) * scale, 0.f, 1.f);
            Expr rolled = v * (gain + v) / (1.f + v * gain);
            return sample(gamma, 4095.f * rolled, 4095);
        };
        RGB rgb{encode(0), encode(1), encode(2)};

        // Initial: the min/max cubic interpolates the middle channel. Its
        // divided difference is a quadratic, including at coincident endpoints.
        Expr lo = low(rgb), hi = high(rgb), mix = 1.f - toneMix;
        Expr base = lo * (toneMix + mix * lo * (3.f - 2.f * lo));
        Expr slope = toneMix + mix * (3.f * (lo + hi) - 2.f * (lo*lo + lo*hi + hi*hi));
        auto tone = [&](Expr value) {
            Expr t = base + (value - lo) * slope;
            Expr toe = t * (x1 + t * (x2 + t * x3));
            return t + max(.45f - .8f * t, 0.f) * (toe - t);
        };
        RGB mapped{tone(rgb.r), tone(rgb.g), tone(rgb.b)};
        // Fixed HSV hue and value: scaling saturation is a linear stretch away
        // from the maximum channel. Fold the Reinhard response into the stretch.
        Expr peak = high(mapped), span = (peak - low(mapped)) * saturation;
        Expr satWhite = max(1.f, .7f * saturation), denom = peak + 1e-10f;
        Expr stretch = peak * saturation * (1.f + span / (denom * satWhite * satWhite)) / (denom + span);
        auto sat = [&](Expr v) { return peak + (v - peak) * stretch; };
        RGB initial{sat(mapped.r), sat(mapped.g), sat(mapped.b)};
        Expr average = (mapped.r + mapped.g + mapped.b) / 3.f;
        initial.r += .5f * (1.f - saturationRed) * (average - initial.r);
        initial = contrastSin(initial, contrast + shadows * (1.f - luma(initial)), true);

        // ModernInitial: base contrast precedes the clamped Rec.601 saturation.
        RGB m = contrastSin(rgb, baseContrast + contrast + shadows * (1.f - luma(rgb)), false);
        m = {clamp(m.r, 0.f, 1.f), clamp(m.g, 0.f, 1.f), clamp(m.b, 0.f, 1.f)};
        Expr gray = luma(m);
        auto chroma = [&](Expr v) { return gray + saturation * (v - gray); };
        RGB modernRgb{chroma(m.r), chroma(m.g), chroma(m.b)};
        output(x, y) = select(off, pack(balanced), modern, pack(modernRgb), pack(initial));
        output.vectorize(x, 4);
        output.specialize(off);
        output.specialize(modern);
    }
};

class Scene : public Generator<Scene> {
public:
    Input<Buffer<uint16_t>> input{"input", 2};
    Output<Buffer<int32_t>> output{"output", 2};
    void generate() {
        count<1, 1, true>(input, output, 256, [](Expr v, Expr) {
            return quantize(cast<float>(reinterpret(Float(16), v)), 255.f, 0.f, 256);
        });
    }
};
using Serial = ByteCounts<false>;
using Parallel = ByteCounts<true>;
using HalfRgb = PostRgb<true>;
using UnormRgb = PostRgb<false>;
} // namespace
HALIDE_REGISTER_GENERATOR(Serial, hist_serial)
HALIDE_REGISTER_GENERATOR(Parallel, hist_parallel)
HALIDE_REGISTER_GENERATOR(Scene, hist_scene)
HALIDE_REGISTER_GENERATOR(Preview, hist_preview)
HALIDE_REGISTER_GENERATOR(PreviewMeter, preview_meter)
HALIDE_REGISTER_GENERATOR(DevelopPreview, develop_preview)
HALIDE_REGISTER_GENERATOR(HalfRgb, hist_half)
HALIDE_REGISTER_GENERATOR(UnormRgb, hist_unorm)
