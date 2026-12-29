// Isolated integer copy of the active alignburst_f16_precise recipe.
// Specialize the default flags: 16/8 tiles, no global prior, 3 GN passes, coupled fit.
// Inputs are padded Q3 L1..4. Displacements stay signed Q12 in each level's units.
#include "Halide.h"
#include "align_pads.h"
#include <array>
using namespace Halide;
namespace {
constexpr int Q = 4096, T = 16, S = 8;
Expr i32(Expr a) { return cast<int32_t>(a); }
Expr wide(Expr a) { return cast<int64_t>(a); }
Expr mag(Expr a) { return wide(abs(a)); }
Expr round_shift(Expr x, int bits) { return (x + (1 << (bits - 1))) >> bits; }
// Sign-symmetric nearest quotient. The fixed positive denominator also makes inactive selects safe.
Expr ratio(Expr n, Expr d) {
    d = max(wide(d), 1);
    Expr q = (mag(n) * Q + (d >> 1)) / d;
    return i32(select(n < 0, -min(q, Q), min(q, Q)));
}
// Scale the five normal-equation coefficients together to <2^24. Products,
// determinant comparisons and the Q12 numerator then fit comfortably in i64.
Expr norm_shift(Expr a, Expr b, Expr c, Expr d, Expr e) {
    Expr peak = max(max(mag(a), mag(b)), max(mag(c), max(mag(d), mag(e))));
    return clamp(40 - i32(count_leading_zeros(cast<uint64_t>(peak) | 1)), 0, 16);
}
// Integer sqrt of Q16 excess variance -> Q8. Input is bounded by the gain at L1.
Expr root(Expr n) {
    Expr y = 0;
    for (int i = 12; i >= 0; --i) {
        Expr t = y + (1 << i);
        y = select(t * t <= n, t, y);
    }
    return y;
}
// Bilinear Q3 -> Q11, with 8 fractional guard bits retained after the first pass.
// Maximum vertical intermediate = 2040*256*4096, below INT32_MAX.
Expr bilinear(Func a, Expr x, Expr y, Expr fx, Expr fy) {
    auto row = [&](int dy) {
        Expr l = i32(a(x, y + dy)), r = i32(a(x + 1, y + dy));
        return round_shift(l * Q + (r - l) * fx, 4);
    };
    Expr lo = row(0), hi = row(1);
    return round_shift(lo * Q + (hi - lo) * fy, 12);
}
void schedule_terms(Func terms, RDom r, Var tx, Var ty) {
    terms.compute_root().parallel(ty);
    terms.update().reorder(tx, ty).parallel(ty);
    Var u("col"), uo("cols"), ui("lane");
    Func part = terms.update().rfactor({{r.x, u}});
    part.compute_at(terms, tx).split(u, uo, ui, 8).unroll(uo).vectorize(ui);
    part.update().split(u, uo, ui, 8).unroll(uo).vectorize(ui).unroll(r.y, 2);
}

class IntegerAlign : public Generator<IntegerAlign> {
  public:
    Input<Buffer<uint16_t>> b1{"b1", 2}, b2{"b2", 2}, b3{"b3", 2}, b4{"b4", 2};
    Input<Buffer<uint16_t>> a1{"a1", 2}, a2{"a2", 2}, a3{"a3", 2}, a4{"a4", 2};
    Input<uint32_t> ns{"ns"}, no{"no"}, signal_floor{"signal_floor"};
    Output<Buffer<int32_t>> motion{"motion", 3};
    void generate() {
        Var x("x"), y("y"), tx("tx"), ty("ty"), c("c"), ch("ch");
        auto wrap = [&](auto &buf) {
            Func f;
            f(x, y) = buf(x, y);
            return f;
        };
        std::array<Func, 5> b = {Func(), wrap(b1), wrap(b2), wrap(b3), wrap(b4)};
        std::array<Func, 5> a = {Func(), wrap(a1), wrap(a2), wrap(a3), wrap(a4)};
        auto pads = halide_align::level_paddings({});
        Expr w = b1.width() - 2 * pads[1], h = b1.height() - 2 * pads[1];
        // 65025/16 * squared noise gain of the cascaded five-tap kernel, Q20.
        const int gain[] = {0, 318622500, 64969897, 15525702, 3839095};
        Func parent;
        for (int l = 4; l >= 1; --l) {
            const std::string id = std::to_string(l);
            const int step = l == 4 ? 2 : 1, radius = l == 4 ? 8 : 1, side = radius * 2 + 1;
            const int candidates = side * side, center = candidates / 2, div = 8 * step * step;
            Expr sx = 0, sy = 0, fx = 0, fy = 0;
            if (l < 4) {
                Expr kx = clamp((tx + 1) / 2, 0, max(0, ((w >> l) - T) / S));
                Expr ky = clamp((ty + 1) / 2, 0, max(0, ((h >> l) - T) / S));
                int cap = (pads[l] - 2) * Q;
                Expr dx = clamp(2 * parent(0, kx, ky), -cap, cap), dy = clamp(2 * parent(1, kx, ky), -cap, cap);
                sx = (dx + (l == 1 ? Q / 2 : 0)) >> 12;
                sy = (dy + (l == 1 ? Q / 2 : 0)) >> 12;
                fx = dx - sx * Q;
                fy = dy - sy * Q;
            }
            Func cost("sad_" + id), score("score_" + id);
            RDom r(0, T, 0, T);
            Expr px = tx * S + r.x, py = ty * S + r.y;
            Expr ox = c % side - radius, oy = c / side - radius;
            Expr ref = b[l](px, py), alt = a[l](px + sx + ox, py + sy + oy);
            if (l == 4) {
                Func dense("half_grid");
                auto tap = [&](int i, int j) { return i32(a[l](x / 2 + i, y / 2 + j)); };
                Expr u = x % 2, v = y % 2;
                dense(x, y) = cast<uint16_t>((2 - u) * (2 - v) * tap(0, 0) + u * (2 - v) * tap(1, 0) +
                                             (2 - u) * v * tap(0, 1) + u * v * tap(1, 1));
                dense.compute_root().vectorize(x, 16).parallel(y);
                alt = dense(2 * px + ox, 2 * py + oy);
                ref = cast<uint16_t>(ref * 4);
            } else if (l > 1) {
                Func warp("fractional_tile_" + id);
                warp(x, y, tx, ty) =
                    cast<uint16_t>(round_shift(bilinear(a[l], tx * S + x + sx, ty * S + y + sy, fx, fy), 8));
                warp.compute_at(cost, tx).vectorize(x, 8);
                alt = warp(r.x + ox, r.y + oy, tx, ty);
            }
            cost(tx, ty, c) = cast<uint32_t>(0);
            cost(tx, ty, c) += cast<uint32_t>(absd(ref, alt));
            cost.compute_root().reorder(c, tx, ty).parallel(ty);
            cost.update().reorder(c, tx, ty).parallel(ty);
            Var u("u"), uo("uo"), ui("ui");
            Func partial = cost.update().rfactor({{r.x, u}});
            partial.compute_at(cost, tx).split(u, uo, ui, 8).unroll(uo).vectorize(ui);
            partial.update().split(u, uo, ui, 8).unroll(uo).vectorize(ui).unroll(r.y, 2);
            score(tx, ty, c) = i32((cost(tx, ty, c) + div / 2) / div);

            Func brightness("brightness_" + id), stats("stats_" + id);
            RDom s(0, 4, 0, 4);
            Expr v = i32(b[l](tx * S + s.x * 4 + 2, ty * S + s.y * 4 + 2));
            brightness(tx, ty) = Tuple(0, 0);
            brightness(tx, ty) = Tuple(brightness(tx, ty)[0] + v, brightness(tx, ty)[1] + v * v);
            brightness.compute_at(stats, ty);
            Expr sum = brightness(tx, ty)[0], sq = brightness(tx, ty)[1];
            // 16 samples of Q3. Texture and noise variances both use Q16 encoded units.
            Expr tex = wide(16 * sq - sum * sum) * 4;
            Expr signal = max(sq, max(1024, i32(signal_floor)));
            Expr variance = min(wide(ns) + (wide(no) * 66585600 + signal / 2) / signal, wide(1) << 32);
            Expr noise = i32((variance * gain[l] + (wide(1) << 35)) >> 36);
            stats(tx, ty) = Tuple(tex, noise);
            stats.compute_root().parallel(ty);
            tex = stats(tx, ty)[0];
            noise = stats(tx, ty)[1];
            Func strength("strength_" + id);
            RDom cand(0, candidates);
            Expr seed = score(tx, ty, center), gain_sad = max(0, seed - minimum(score(tx, ty, cand)) - 64);
            Expr excess = max(noise - 65536, 0), allowance = max(48 * root(excess), 256);
            Expr texture = clamp(((tex << 16) / max(noise, 65536)) - 65536, 0, 65536);
            Expr ambiguity = clamp(131072 - (wide(gain_sad) << 24) / allowance, 0, 65536);
            strength(tx, ty) = i32((texture * ambiguity * min(excess, 65536) + (wide(1) << 31)) >> 32);
            strength.compute_root().parallel(ty);
            // 1-exp(-r^2/2), Q16. As in the float path, beyond 16 use full penalty.
            const int lut[] = {0,     25786, 41427, 50913, 56667, 60156, 62273, 63557, 64336,
                               64808, 65094, 65268, 65374, 65437, 65476, 65500, 65514};
            RDom rc(0, candidates);
            Expr dx = rc % side - radius, dy = rc / side - radius, d2 = dx * dx + dy * dy, penalty = 65536;
            for (int i = (l == 4 ? 16 : 2); i >= 0; i--)
                penalty = select(d2 == i, lut[i], penalty);
            Expr wt = strength(tx, ty);
            Expr centered = score(tx, ty, rc) + i32((wide(wt) * penalty + (1 << 25)) >> 26);
            Expr remaining = (65536 - wt + 512) >> 10;
            Func best("winner_" + id);
            best(tx, ty) =
                argmin(select(centered + remaining < seed, centered, (1 << 30) + i32(abs(dx) + abs(dy))));
            best.compute_root().parallel(ty);
            Expr winner = clamp(best(tx, ty)[0], 0, candidates - 1);
            Func initial("initial_" + id);
            Expr frac = select(ch == 0, fx, fy);
            initial(ch, tx, ty) = select(ch == 0, sx * Q + (winner % side - radius) * (Q / step),
                                         sy * Q + (winner / side - radius) * (Q / step)) +
                                  (l == 1 ? Expr(0) : frac);
            initial.compute_root().parallel(ty);
            if (l == 1) {
                Expr inherited = select(winner == center, frac, 0);
                Expr ax = px + (initial(0, tx, ty) >> 12), ay = py + (initial(1, tx, ty) >> 12);
                auto tap = [&](int i, int j) { return i32(a[l](ax + i, ay + j)); };
                auto square = [&](int i, int j) {
                    Expr e = i32(ref) - tap(i, j);
                    return e * e;
                };
                Func fit("five_point_fit");
                fit(tx, ty) = Tuple(0, 0, 0, 0, 0, 0);
                fit(tx, ty) = Tuple(fit(tx, ty)[0] + square(0, 0), fit(tx, ty)[1] + square(-1, 0),
                                    fit(tx, ty)[2] + square(1, 0), fit(tx, ty)[3] + square(0, -1),
                                    fit(tx, ty)[4] + square(0, 1),
                                    fit(tx, ty)[5] + (tap(1, 0) - tap(-1, 0)) * (tap(0, 1) - tap(0, -1)));
                schedule_terms(fit, r, tx, ty);
                // Twice the Q6 Hessian avoids losing one bit in xy, bx and by.
                auto f = [&](int i) { return wide(fit(tx, ty)[i]); };
                Expr xx = 2 * (f(1) + f(2) - 2 * f(0)), yy = 2 * (f(3) + f(4) - 2 * f(0)), xy = f(5),
                     bx = f(1) - f(2), by = f(3) - f(4);
                Expr shift = norm_shift(xx, yy, xy, bx, by);
                Expr den = select(ch == 0, xx, yy),
                     one = select(den > 8192, ratio(select(ch == 0, bx, by), den), inherited);
                Expr strong = xx > 8192 && yy > 8192;
                xx = xx >> shift;
                yy = yy >> shift;
                xy = xy >> shift;
                bx = bx >> shift;
                by = by >> shift;
                Expr det = xx * yy - xy * xy, trace = xx + yy;
                Expr valid = strong && det * 100 > trace * trace;
                Expr coupled = ratio(select(ch == 0, yy * bx - xy * by, xx * by - xy * bx), det);
                motion(ch, tx, ty) =
                    initial(ch, tx, ty) + clamp(select(valid, coupled, one), -3 * Q / 4, 3 * Q / 4);
                motion.compute_root().parallel(ty);
                break;
            }
            Func state = initial;
            auto sample = [&](Func field) {
                Expr dx = field(0, tx, ty), dy = field(1, tx, ty);
                int cap = pads[l] - 2;
                return bilinear(a[l], px + clamp(dx >> 12, -cap, cap), py + clamp(dy >> 12, -cap, cap),
                                dx & (Q - 1), dy & (Q - 1));
            };
            for (int it = 0; it < 3; it++) {
                Func terms("gn_" + id + "_" + std::to_string(it));
                auto base = [&](int i, int j) { return i32(b[l](px + i, py + j)); };
                Expr gx = base(1, 0) - base(-1, 0), gy = base(0, 1) - base(0, -1);
                Expr err = round_shift(sample(state), 4) - base(0, 0) * 16;
                terms(tx, ty) = Tuple(0, 0, 0, wide(0), wide(0));
                terms(tx, ty) =
                    Tuple(terms(tx, ty)[0] + gx * gx, terms(tx, ty)[1] + gx * gy, terms(tx, ty)[2] + gy * gy,
                          terms(tx, ty)[3] + wide(gx * err), terms(tx, ty)[4] + wide(gy * err));
                schedule_terms(terms, r, tx, ty);
                // Put all coefficients into Q11, then normalize for the 2x2 solve.
                Expr xx = wide(terms(tx, ty)[0]) * 8, xy = wide(terms(tx, ty)[1]) * 8,
                     yy = wide(terms(tx, ty)[2]) * 8;
                Expr bx = terms(tx, ty)[3], by = terms(tx, ty)[4];
                Expr shift = norm_shift(xx, yy, xy, bx, by);
                Expr valid = xx + yy > 2048 && tex > max(noise, 1024);
                xx = xx >> shift;
                yy = yy >> shift;
                xy = xy >> shift;
                bx = bx >> shift;
                by = by >> shift;
                Expr trace = xx + yy, lambda = (trace + (2048 >> shift) + 5000) / 10000;
                valid = valid && xx * yy - xy * xy > trace * trace / 100000;
                Expr det = (xx + lambda) * (yy + lambda) - xy * xy;
                Expr inc = ratio(select(ch == 0, xy * by - (yy + lambda) * bx, xy * bx - (xx + lambda) * by), det);
                Func next("update_" + id + "_" + std::to_string(it));
                int cap = (pads[l] - 2) * Q;
                next(ch, tx, ty) =
                    clamp(state(ch, tx, ty) + select(valid, inc, 0), max(initial(ch, tx, ty) - 4 * Q, -cap),
                          min(initial(ch, tx, ty) + 4 * Q, cap));
                next.compute_root().parallel(ty);
                state = next;
            }
            Func residual("residual_" + id), accepted("accepted_" + id);
            residual(tx, ty) = 0;
            // Use the native Q3 base even at L4 (the cost raster above scales by four).
            residual(tx, ty) += i32(abs(sample(state) - i32(b[l](px, py)) * 256));
            schedule_terms(residual, r, tx, ty);
            accepted(ch, tx, ty) = select(residual(tx, ty) + 16 * 2048 < score(tx, ty, winner) * 2048,
                                          state(ch, tx, ty), initial(ch, tx, ty));
            accepted.compute_root().parallel(ty);
            parent = accepted;
        }
    }
};
} // namespace
HALIDE_REGISTER_GENERATOR(IntegerAlign, integer_align)
