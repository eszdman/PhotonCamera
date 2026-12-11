#include "Halide.h"

namespace {
using namespace Halide;

// All consumers scatter samples into the same channel-major reduction. Only
// the texel decoding, lattice and number of channels/bins differ. The partial
// histograms are private: no atomics or concurrent updates to a bin.
template<int PixelChannels, int Channels, int Step, bool Parallel, class Input, class Output, class Bin>
void count(Input& input, Output& output, Expr bins, Bin toBin) {
    input.dim(0).set_min(0).set_stride(1);
    input.dim(1).set_min(0);
    output.dim(0).set_bounds(0, bins).set_stride(1);
    output.dim(1).set_bounds(0, Channels).set_stride(bins);
    Expr width = input.dim(0).extent() / PixelChannels, height = input.dim(1).extent();
    Expr rows = height / Step + (height % Step != 0);
    RDom sample(0, width / Step + (width % Step != 0), 0, rows, "sample");
    Var bin("bin"), channel("channel");
    output(bin, channel) = 0;
    Expr value = input(PixelChannels * Step * sample.x + channel, Step * sample.y);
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

template<bool Parallel, int Step>
class ByteCounts : public Generator<ByteCounts<Parallel, Step>> {
    using Base = Generator<ByteCounts<Parallel, Step>>;
public:
    typename Base::template Input<Buffer<uint8_t>> input{"input", 2};
    typename Base::template Output<Buffer<int32_t>> output{"output", 2};
    void generate() {
        count<4, 3, Step, Parallel>(input, output, 256, [](Expr v, Expr) { return v; });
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
        count<4, 3, 3, true>(input, output, bins, [&](Expr v, Expr c) {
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
        count<1, 1, 3, true>(input, output, 256, [](Expr v, Expr) {
            return quantize(cast<float>(reinterpret(Float(16), v)), 255.f, 0.f, 256);
        });
    }
};
using Serial = ByteCounts<false, 3>;
using Parallel = ByteCounts<true, 3>;
using Base = ByteCounts<true, 1>;
using HalfRgb = PostRgb<true>;
using UnormRgb = PostRgb<false>;
} // namespace
HALIDE_REGISTER_GENERATOR(Serial, hist_serial)
HALIDE_REGISTER_GENERATOR(Parallel, hist_parallel)
HALIDE_REGISTER_GENERATOR(Base, hist_base)
HALIDE_REGISTER_GENERATOR(Scene, hist_scene)
HALIDE_REGISTER_GENERATOR(HalfRgb, hist_half)
HALIDE_REGISTER_GENERATOR(UnormRgb, hist_unorm)
