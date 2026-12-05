#include "observations.h"
#include <algorithm>
#include <cmath>
#include <stdexcept>

namespace halide_align {
namespace {
template <typename T> int box_sum(const T *p, int stride) {
    return int(p[0]) + p[1] + p[stride] + p[stride + 1];
}
struct Moments {
    int xx = 0, xy = 0, yy = 0, xt = 0, yt = 0, abs_error = 0;
    void add(int gx, int gy, int t) {
        xx += gx * gx;
        xy += gx * gy;
        yy += gy * gy;
        xt += gx * t;
        yt += gy * t;
        abs_error += std::abs(t);
    }
    void store(float *out, float scale, int samples, float prior_x, float prior_y) const {
        float trace = xx + yy + 1e-5f * scale * scale;
        float ridge = .018f * trace + .000002f * scale * scale * samples;
        float a = xx + ridge, b = yy + ridge, det = a * b - float(xy) * xy;
        float vx = ridge * prior_x - xt, vy = ridge * prior_y - yt;
        out[0] = std::clamp((b * vx - xy * vy) / det, -2.f, 2.f);
        out[1] = std::clamp((a * vy - xy * vx) / det, -2.f, 2.f);
        out[2] = (xx - yy) / trace;
        out[3] = 2.f * xy / trace;
        out[4] = std::sqrt(trace / samples) * (16 / scale);
        out[5] = abs_error * (16 / (samples * scale));
    }
};
template <typename T>
void measure(const L0Reference &a, MatcherL0Plane b, const T *alt, float scale, const float *seed,
             float *feat, std::size_t step, float *anchor, int threads) {
    int nx = (a.width - 16) / 8 + 1, ny = (a.height - 16) / 8 + 1;
    int sx = std::max(1, (a.width / 2 - 16) / 8 + 1), sy = std::max(1, (a.height / 2 - 16) / 8 + 1);
#pragma omp parallel for num_threads(threads)
    for (int j = 0; j < ny; ++j) {
        float v = std::clamp((16 * j - 15.f) / 32, 0.f, float(sy - 1));
        int y0 = int(v), y1 = std::min(y0 + 1, sy - 1);
        for (int i = 0; i < nx; ++i) {
            float u = std::clamp((16 * i - 15.f) / 32, 0.f, float(sx - 1));
            int x0 = int(u), x1 = std::min(x0 + 1, sx - 1);
            float s[2];
            for (int c = 0; c < 2; ++c) {
                auto at = [&](int x, int y) { return seed[2 * (y * sx + x) + c]; };
                float top = at(x0, y0) + (u - x0) * (at(x1, y0) - at(x0, y0));
                float bot = at(x0, y1) + (u - x0) * (at(x1, y1) - at(x0, y1));
                s[c] = top + (v - y0) * (bot - top);
            }
            int ix = int(std::floor(s[0] + .5f)), iy = int(std::floor(s[1] + .5f));
            int x = i * 8, y = j * 8;
            int bx = std::clamp(x + ix, 0, b.width - 16), by = std::clamp(y + iy, 0, b.height - 16);
            const uint16_t *r = a.sums.data() + y * a.width + x + 4;
            const T *t = alt + by * b.row_stride + bx + 4;
            int costs[9] = {};
            for (int py : {4, 11}) {
                auto refrow = r + py * a.width;
                for (int dy = -1; dy <= 1; ++dy) {
                    auto altrow = t + (py + dy) * b.row_stride;
                    for (int dx = -1; dx <= 1; ++dx) {
                        int sad = 0;
                        for (int k = 0; k < 8; ++k) {
                            sad += std::abs(int(refrow[k]) - box_sum(altrow + dx + k, b.row_stride));
                        }
                        costs[3 * (dy + 1) + dx + 1] += sad;
                    }
                }
            }
            int win = 4;
            float best = costs[4];
            for (int k = 0; k < 9; ++k) {
                float score = costs[k] + .008f * scale * (std::abs(k % 3 - 1) + std::abs(k / 3 - 1));
                if (score < best) {
                    best = score;
                    win = k;
                }
            }
            int dx = win % 3 - 1, dy = win / 3 - 1;
            t += dy * b.row_stride + dx;
            Moments outer, inner;
            for (int py : {2, 4, 6, 8, 10, 12}) {
                auto ar = r + py * a.width;
                auto br = t + py * b.row_stride;
                for (int k = 0; k < 8; ++k) {
                    // Box-filter temporal residual and central gradients over the same 2x2 CFA-quad
                    // neighborhood.
                    const int sa = a.width, sb = b.row_stride;
                    auto ra = ar + k;
                    auto rb = br + k;
                    int gx = (int(ra[1]) - ra[-1] + box_sum(rb + 1, sb) - box_sum(rb - 1, sb)) / 4;
                    int gy = (int(ra[sa]) - ra[-sa] + box_sum(rb + sb, sb) - box_sum(rb - sb, sb)) / 4;
                    int residual = box_sum(rb, sb) - ra[0];
                    // Keep Q3 products and their 48-sample sums inside int32.
                    if constexpr (sizeof(T) == 2) {
                        gx /= 2;
                        gy /= 2;
                        residual /= 2;
                    }
                    outer.add(gx, gy, residual);
                    if (py >= 4 && py <= 10 && k >= 2 && k < 6)
                        inner.add(gx, gy, residual);
                }
            }
            int n = j * nx + i;
            float f[16];
            anchor[2 * n] = ix + dx;
            anchor[2 * n + 1] = iy + dy;
            f[12] = s[0] - anchor[2 * n];
            f[13] = s[1] - anchor[2 * n + 1];
            outer.store(f, scale * (sizeof(T) == 2 ? 2 : 4), 48, f[12], f[13]);
            inner.store(f + 6, scale * (sizeof(T) == 2 ? 2 : 4), 16, f[12], f[13]);
            f[14] = (costs[4] - costs[win]) / (4 * scale);
            f[15] = costs[win] / (4 * scale);
            for (int c = 0; c < 16; ++c)
                feat[c * step + n] = f[c];
        }
    }
}
} // namespace
L0Reference::L0Reference(MatcherL0Plane p) : width(p.width), height(p.height), precise(p.q3 != nullptr) {
    if (width < 16 || height < 16 || p.row_stride < width || bool(p.u8) == bool(p.q3))
        throw std::invalid_argument("Invalid reference L0");
    sums.resize(std::size_t(width) * height);
    auto filter = [&](auto src) {
        for (int y = 0; y < height; ++y) {
            auto a = src + std::size_t(y) * p.row_stride;
            auto b = y + 1 < height ? a + p.row_stride : a;
            auto row = sums.data() + std::size_t(y) * width;
            for (int x = 0; x < width - 1; ++x)
                row[x] = a[x] + a[x + 1] + b[x] + b[x + 1];
            row[width - 1] = 2 * (a[width - 1] + b[width - 1]);
        }
    };
    if (precise)
        filter(p.q3);
    else
        filter(p.u8);
}
void observe_l0(const L0Reference &a, MatcherL0Plane b, const float *seed, float *feat, std::size_t step,
                float *anchor, int threads) {
    if (b.width != a.width || b.height != a.height || b.row_stride < b.width || bool(b.q3) != a.precise ||
        bool(b.u8) == a.precise)
        throw std::invalid_argument("Invalid alternate L0");
    if (b.u8)
        measure(a, b, b.u8, 255, seed, feat, step, anchor, threads);
    else
        measure(a, b, b.q3, 2040, seed, feat, step, anchor, threads);
}
} // namespace halide_align
