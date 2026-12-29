// Standalone scheduling experiment; no change to the camera's AOT package.
#include <Halide.h>
#include <algorithm>
#include <string>
#include <vector>

namespace {
using namespace Halide;
constexpr int W = 320, H = 240, K = 24, N = 512;
struct Size { int w, h; };

class Classic : public Generator<Classic> {
    Var x{"x"}, y{"y"}, k{"k"};
public:
    GeneratorParam<int> folded_levels{"folded_levels", 0, 0, 3};
    Input<Buffer<uint32_t>> input{"input", 2};
    Input<Buffer<float>> lut{"lut", 2};
    Output<Buffer<uint32_t>> output{"output", 2};

    void generate() {
        input.dim(0).set_bounds(0, W);
        input.dim(1).set_bounds(0, H).set_stride(W);
        output.dim(0).set_bounds(0, W);
        output.dim(1).set_bounds(0, H).set_stride(W);
        lut.dim(0).set_bounds(0, N);
        lut.dim(1).set_bounds(0, K).set_stride(N);
        std::vector<Size> dims{{W,H}};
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
        auto channel = [&](int shift) {
            return cast<float>((input(x,y) >> shift) & 255) * (1.f/255);
        };
        gray[0](x,y) = channel(0)*.2126f + channel(8)*.7152f + channel(16)*.0722f;
        // Match LocalLaplacian2's clamped 5-tap binomial, not the 4-tap example.
        auto reduce = [&](Func src, Func dst, Size s, bool anchors) {
            Func vertical;
            auto point = [&](Expr px, Expr py) -> Expr {
                py = clamp(py, 0, s.h - 1);
                if (anchors) return src(px, py, k);
                return src(px, py);
            };
            auto blur = [](auto tap) {
                return ((tap(-2)+tap(2)) + 4.f*(tap(-1)+tap(1)) + 6.f*tap(0)) * (1.f/16);
            };
            Expr v = blur([&](int i) { return point(x, 2*y+i); });
            if (anchors) vertical(x,y,k) = v;
            else vertical(x,y) = v;
            Expr h = blur([&](int i) -> Expr {
                Expr px = clamp(2*x+i, 0, s.w-1);
                if (anchors) return vertical(px,y,k);
                return vertical(px,y);
            });
            if (anchors) {
                dst(x,y,k) = h;
                dst.reorder(x,k,y).reorder_storage(x,k,y);
                vertical.compute_at(dst,k);
            } else {
                dst(x,y) = h;
                vertical.compute_at(dst,y);
            }
            if (s.w >= 8) vertical.vectorize(x,4,TailStrategy::GuardWithIf);
        };
        auto lookup = [&](Expr g, Expr row) {
            Expr t = clamp(g,0.f,1.f)*(N-1);
            Expr lo = clamp(cast<int>(t),0,N-2);
            return lerp(lut(lo,row),lut(lo+1,row),t-lo);
        };
        for (int j = 0; j <= last; ++j) {
            if (j) reduce(gray[j-1],gray[j],dims[j-1],false);
            gray[j].compute_root();
            if (dims[j].w >= 4) gray[j].vectorize(x,4,TailStrategy::GuardWithIf);
            if (j < start) continue;
            if (j == start) {
                remapped[j](x,y,k) = lookup(gray[j](x,y), k);
                remapped[j].reorder(x,k,y).reorder_storage(x,k,y);
            } else reduce(remapped[j-1],remapped[j],dims[j-1],true);
            remapped[j].compute_root();
            if (dims[j].w >= 4) remapped[j].vectorize(x,4,TailStrategy::GuardWithIf);
        }
        // Even output phases use 1:6:1, odd phases use 1:1. Keep the
        // fine pixel's anchor fixed across all taps, before interpolation.
        for (int j = last-1; j >= 0; --j) {
            Size s = dims[j+1];
            Func prev = j+1 == last ? gray[last] : rebuilt[j+1];
            Expr g = clamp(gray[j](x,y),0.f,1.f);
            Expr a = g*K-.5f, lo = clamp(cast<int>(floor(a)),0,K-2), f = clamp(a-lo,0.f,1.f);
            auto remap = [&](int level, Expr xx, Expr yy) {
                if (level >= start && j >= start)
                    return lerp(remapped[level](xx,yy,lo),remapped[level](xx,yy,lo+1),f);
                Expr luma = gray[level](xx,yy);
                return lerp(lookup(luma,lo),lookup(luma,lo+1),f);
            };
            auto expand = [&](Expr pos, auto tap) {
                Expr m = tap(-1), c = tap(0), p = tap(1);
                return select((pos&1) == 0, (m + 6.f*c + p)*.125f, (c+p)*.5f);
            };
            Expr difference = expand(y,[&](int dy) {
                Expr cy = clamp(y/2+dy,0,s.h-1);
                return expand(x,[&](int dx) {
                    Expr cx = clamp(x/2+dx,0,s.w-1);
                    return prev(cx,cy) - remap(j+1,cx,cy);
                });
            });
            rebuilt[j](x,y) = remap(j,x,y) + difference;
        }
        Expr gain = (rebuilt[0](x,y)+1.f/4096)/(gray[0](x,y)+1.f/4096);
        auto pack = [&](int shift) {
            return cast<uint32_t>(clamp(channel(shift)*gain*255.f+.5f,0.f,255.f)) << shift;
        };
        output(x,y) = pack(0) | pack(8) | pack(16) | (input(x,y) & (cast<uint32_t>(255)<<24));
        output.vectorize(x,4);
        for (int j = 0; j < last; ++j) {
            Func r = rebuilt[j];
            if (j >= folded_levels) r.compute_root();
            else if (j == 0) r.store_root().compute_at(output,y).fold_storage(y,1);
            else r.store_root().compute_at(rebuilt[j-1],y).fold_storage(y,4);
            if (dims[j].w >= 4) r.vectorize(x,4,TailStrategy::GuardWithIf);
        }
    }
};
} // namespace
HALIDE_REGISTER_GENERATOR(Classic, classic_llf)
