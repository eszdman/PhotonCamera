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
HALIDE_REGISTER_GENERATOR(HalfRgb, hist_half)
HALIDE_REGISTER_GENERATOR(UnormRgb, hist_unorm)
