// Classic LocalLaplacian2 for the 320 x 240 CPU inset. All kernels consume
// packed RGBA8 and a 512 x 25 table: 24 sampled curves plus a parameter row.
#include <Halide.h>
#include <algorithm>
#include <string>
#include <vector>

namespace {
using namespace Halide;
constexpr int W = 320, H = 240, K = 24, N = 512;
struct Size {
    int w, h;
};

class MicroLlf : public Generator<MicroLlf> {
    Var x{"x"}, y{"y"}, k{"k"};

public:
    // Only use the quadratic limb when midtone >= .5. Otherwise a tap can
    // leave the polynomial domain; the caller must choose the sampled LUT.
    GeneratorParam<bool> analytic{"analytic", true};
    GeneratorParam<int> stripes{"stripes", 2, 2, 4};
    Input<Buffer<uint32_t>> input{"input", 2};
    Input<Buffer<float>> lut{"lut", 2};
    Output<Buffer<uint32_t>> output{"output", 2};

    void generate() {
        input.dim(0).set_bounds(0, W);
        input.dim(1).set_bounds(0, H).set_stride(W);
        output.dim(0).set_bounds(0, W);
        output.dim(1).set_bounds(0, H).set_stride(W);
        lut.dim(0).set_bounds(0, N);
        lut.dim(1).set_bounds(0, K + 1).set_stride(N);

        std::vector<Size> dims{{W, H}};
        while (std::max(dims.back().w, dims.back().h) > 2) {
            Size s = dims.back();
            dims.push_back({(s.w + 1) / 2, (s.h + 1) / 2});
        }
        constexpr int start = 3; // 40x30: first level with both axes <= 64
        const int last = int(dims.size()) - 1;
        std::vector<Func> gray, remapped, rebuilt;
        for (int j = 0; j <= last; ++j) {
            gray.emplace_back("gray" + std::to_string(j));
            remapped.emplace_back("packed" + std::to_string(j));
            rebuilt.emplace_back("recon" + std::to_string(j));
        }
        auto channel = [&](int shift) { return cast<float>((input(x, y) >> shift) & 255) * (1.f / 255); };
        gray[0](x, y) = channel(0) * .2126f + channel(8) * .7152f + channel(16) * .0722f;

        // Match LocalLaplacian2's clamped, separable 5-tap binomial filter.
        auto reduce = [&](Func src, Func dst, Size s, bool anchors) {
            Func vertical;
            auto point = [&](Expr px, Expr py) -> Expr {
                py = clamp(py, 0, s.h - 1);
                if (anchors) return src(px, py, k);
                return src(px, py);
            };
            auto blur = [](auto tap) {
                return ((tap(-2) + tap(2)) + 4.f * (tap(-1) + tap(1)) + 6.f * tap(0)) * (1.f / 16);
            };
            Expr v = blur([&](int i) { return point(x, 2 * y + i); });
            if (anchors)
                vertical(x, y, k) = v;
            else
                vertical(x, y) = v;
            Expr h = blur([&](int i) -> Expr {
                Expr px = clamp(2 * x + i, 0, s.w - 1);
                if (anchors) return vertical(px, y, k);
                return vertical(px, y);
            });
            if (anchors) {
                dst(x, y, k) = h;
                dst.reorder(x, k, y).reorder_storage(x, k, y);
                vertical.compute_at(dst, k);
            } else {
                dst(x, y) = h;
                vertical.compute_at(dst, y);
            }
            if (s.w >= 8) vertical.vectorize(x, 4, TailStrategy::GuardWithIf);
        };

        auto lookup = [&](Expr g, Expr row) {
            Expr t = clamp(g, 0.f, 1.f) * (N - 1);
            Expr lo = clamp(cast<int>(t), 0, N - 2);
            return lerp(lut(lo, row), lut(lo + 1, row), t - lo);
        };

        // Start the shared 24-anchor pyramid at 40 x 30. Finer scales use
        // the gray pyramid and evaluate the remap at reconstruction time.
        for (int j = 0; j <= last; ++j) {
            if (j) reduce(gray[j - 1], gray[j], dims[j - 1], false);
            gray[j].compute_root();
            if (dims[j].w >= 4) gray[j].vectorize(x, 4, TailStrategy::GuardWithIf);
            if (j < start) continue;
            if (j == start) {
                remapped[j](x, y, k) = lookup(gray[j](x, y), k);
                remapped[j].reorder(x, k, y).reorder_storage(x, k, y);
            } else
                reduce(remapped[j - 1], remapped[j], dims[j - 1], true);
            remapped[j].compute_root();
            if (dims[j].w >= 4) remapped[j].vectorize(x, 4, TailStrategy::GuardWithIf);
        }

        // The extra row stores detail, (shadows + highlights - 2)/(8*sigma),
        // (shadows - highlights)/(8*sigma) and 1/(4*sigma*sigma), respectively.
        Expr detail = lut(0, K), mean = lut(1, K), asym = lut(2, K), inv = lut(3, K);
        auto envelope = [](Expr z) {
            // Chebyshev interpolant of exp(-1.5 z) on [0,1], raised to 4.
            Expr p = -.03049775924f;
            for (float coeff : {.1787184576f, -.5468417665f, 1.121452974f, -1.499700948f, .9999958598f})
                p = p * z + coeff;
            p = p * p;
            return p * p;
        };

        // Even output phases use 1:6:1, odd phases use 1:1. Keep the
        // fine pixel's anchor fixed across all taps, before interpolation.
        for (int j = last - 1; j >= 0; --j) {
            Size s = dims[j + 1];
            Func prev = j + 1 == last ? gray[last] : rebuilt[j + 1];
            Expr g = clamp(gray[j](x, y), 0.f, 1.f);
            Expr a = g * K - .5f, lo = clamp(cast<int>(floor(a)), 0, K - 2), f = clamp(a - lo, 0.f, 1.f);
            Expr lower = (cast<float>(lo) + .5f) * (1.f / K);
            Expr step = 1.f / K;
            auto remap = [&](int level, Expr xx, Expr yy) {
                if (level >= start && j >= start)
                    return lerp(remapped[level](xx, yy, lo), remapped[level](xx, yy, lo + 1), f);
                Expr luma = gray[level](xx, yy);
                if (!analytic) return lerp(lookup(luma, lo), lookup(luma, lo + 1), f);

                // Keep both signs for the quadratic term. Approximate the
                // smooth term once at mean offset u, correcting its curvature
                // with the variance v of the two neighboring anchor offsets.
                Expr d = luma - lower;
                Expr e = d - step, u = d - f * step, z = u * u * inv;
                Expr v = f * (1.f - f) * (step * step);
                Expr piece = mean * lerp(d * abs(d), e * abs(e), f) + asym * (u * u + v);
                Expr gain = detail * (1.f - 18.f * v * inv), tilt = detail * (72.f * v * inv);
                return luma + piece + u * envelope(z) * (gain + tilt * z);
            };
            auto expand = [&](Expr pos, auto tap) {
                Expr m = tap(-1), c = tap(0), p = tap(1);
                return select((pos & 1) == 0, (m + 6.f * c + p) * .125f, (c + p) * .5f);
            };
            Expr difference = expand(y, [&](int dy) {
                Expr cy = clamp(y / 2 + dy, 0, s.h - 1);
                return expand(x, [&](int dx) {
                    Expr cx = clamp(x / 2 + dx, 0, s.w - 1);
                    return prev(cx, cy) - remap(j + 1, cx, cy);
                });
            });
            rebuilt[j](x, y) = remap(j, x, y) + difference;
        }

        Expr gain = (rebuilt[0](x, y) + 1.f / 4096) / (gray[0](x, y) + 1.f / 4096);
        auto pack = [&](int shift) {
            return cast<uint32_t>(clamp(channel(shift) * gain * 255.f + .5f, 0.f, 255.f)) << shift;
        };
        output(x, y) = pack(0) | pack(8) | pack(16) | (input(x, y) & (cast<uint32_t>(255) << 24));

        // The stripes share the coarse pyramid, not the folded fine rows.
        // The runtime can also execute the same tasks sequentially.
        Var stripe{"stripe"};
        if (analytic) output.split(y, stripe, y, H / int(stripes)).parallel(stripe);
        output.vectorize(x, 4);
        for (int j = 0; j < last; ++j) {
            Func r = rebuilt[j];
            if (j >= 2) {
                r.compute_root();
            } else {
                if (analytic)
                    r.store_at(output, stripe);
                else
                    r.store_root();
                if (j == 0)
                    r.compute_at(output, y).fold_storage(y, 1);
                else
                    r.compute_at(rebuilt[j - 1], y).fold_storage(y, 4);
            }
            // Eight fine pixels split into four lanes per horizontal phase.
            if (dims[j].w >= 4) r.vectorize(x, analytic && j < start ? 8 : 4, TailStrategy::GuardWithIf);
        }
    }
};
} // namespace

HALIDE_REGISTER_GENERATOR(MicroLlf, micro_llf)
