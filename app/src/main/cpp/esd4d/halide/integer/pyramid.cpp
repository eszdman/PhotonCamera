#include "pyramid.hpp"
#include "RawTasks.hpp"
#include <atomic>
#include "align_pads.h"
#include <algorithm>
#include <stdexcept>
#include <vector>

namespace intalign {
namespace {
using Plane = Halide::Runtime::Buffer<uint16_t>;
constexpr uint32_t one = 1u << 24;
constexpr int peak = 2040;

// The least positive binary16 subnormal is exactly one Q24 unit.
constexpr auto half_table() {
    std::array<uint32_t, 0x3c01> values{};
    for (unsigned i = 0; i < values.size(); ++i) {
        const unsigned e = i >> 10;
        values[i] = e ? ((i & 1023u) + 1024u) << (e - 1) : i;
    }
    return values;
}
constexpr auto half = half_table();

struct Encode {
    // round(2040 * sqrt(sum / (4*white))) >= q exactly when
    // 2040^2 * sum >= (2*q-1)^2 * white. No division in the pixel loop.
    uint32_t threshold[peak + 2];
    uint16_t lower[17 * 1024 + 1];

    explicit Encode(uint32_t white) {
        constexpr uint64_t divisor = peak * peak;
        threshold[0] = 0;
        for (int q = 1; q <= peak; ++q) {
            const uint64_t odd = 2 * q - 1;
            uint64_t first = (odd * odd * white + divisor - 1) / divisor;
            threshold[q] = static_cast<uint32_t>(std::min<uint64_t>(first, 4 * one + 1));
        }
        threshold[peak + 1] = 4 * one + 1;
        // Retain the top 11 significant bits of the sum. Each bucket spans
        // <1 output unit: sqrt(1+1/1024)-1 < 1/2048, peak < 2048.
        int q = 0;
        for (int i = 0; i <= 17 * 1024; ++i) {
            const int shift = std::max(0, i / 1024 - 1);
            const uint32_t sum = uint32_t(i - 1024 * shift) << shift;
            while (sum >= threshold[q + 1])
                ++q;
            lower[i] = static_cast<uint16_t>(q);
        }
    }

    uint16_t operator()(uint32_t sum) const {
        const int shift = 21 - __builtin_clz(sum | 1024u);
        const unsigned q = lower[(sum >> shift) + 1024 * shift];
        return static_cast<uint16_t>(q + (sum >= threshold[q + 1]));
    }
};

int mirror(int i, int n) {
    const int period = 2 * (n - 1);
    i %= period;
    if (i < 0)
        i += period;
    return std::min(i, period - i);
}

void decimate(int w, int h, const uint16_t *raw, const Encode &encode, Plane &out) {
    const int nx = w / 2, ny = h / 2, pad = -out.dim(0).min();
    // Accept both representations of zero, reject non-normalized input.
    std::atomic<bool> invalid{false};
    auto *origin = &out(0, 0);
    const auto stride = out.dim(1).stride();
    photon::esd4d::forRawChunks(ny, 16, [&](int first, int end) {
        for (int y = first; y < end; ++y) {
            const auto *a = raw + size_t(2 * y) * w;
            const auto *b = a + w;
            auto *row = origin + size_t(y) * stride;
            for (int x = 0; x < nx; ++x) {
                const int i = 2 * x;
                uint16_t p = a[i], q = a[i + 1], r = b[i], s = b[i + 1];
                if (std::max({p, q, r, s}) > 0x3c00) {
                    if (p == 0x8000)
                        p = 0;
                    if (q == 0x8000)
                        q = 0;
                    if (r == 0x8000)
                        r = 0;
                    if (s == 0x8000)
                        s = 0;
                    if (std::max({p, q, r, s}) > 0x3c00) {
                        invalid.store(true, std::memory_order_relaxed);
                        row[x] = 0;
                        continue;
                    }
                }
                row[x] = encode(half[p] + half[q] + half[r] + half[s]);
            }
            for (int x = 1; x <= pad; ++x) {
                row[-x] = row[mirror(-x, nx)];
                row[nx - 1 + x] = row[mirror(nx - 1 + x, nx)];
            }
        }
    });
    if (invalid)
        throw std::invalid_argument("Expected normalized binary16 pixels");
    for (int y = 1; y <= pad; ++y) {
        std::copy_n(&out(-pad, mirror(-y, ny)), out.width(), &out(-pad, -y));
        std::copy_n(&out(-pad, mirror(ny - 1 + y, ny)), out.width(), &out(-pad, ny - 1 + y));
    }
}

void downsample(const Plane &src, Plane &dst) {
    // Halide pads each preceding level by 2*pad+1. In storage coordinates
    // the filter center is 2*x+1; only the first tap at x=0 needs clamping.
    const int n = dst.width(), rows = src.height(), outRows = dst.height();
    const int stride = src.dim(1).stride();
    const auto *input = src.data();
    auto *output = dst.data();
    Plane horizontal(n, rows);
    auto *tmp = horizontal.data();
    photon::esd4d::forRawChunks(rows, 16, [&](int first, int end) {
        for (int y = first; y < end; ++y) {
            const auto *p = input + size_t(y) * stride;
            auto *t = tmp + size_t(y) * n;
            t[0] = 5 * p[0] + 6 * p[1] + 4 * p[2] + p[3];
            for (int x = 1; x < n; ++x) {
                const int i = 2 * x;
                t[x] = p[i - 1] + 4 * (p[i] + p[i + 2]) + 6 * p[i + 1] + p[i + 3];
            }
        }
    });
    photon::esd4d::forRawChunks(outRows, 16, [&](int first, int end) {
        for (int y = first; y < end; ++y) {
            const auto *p = tmp + size_t(2 * y) * n;
            const auto *prev = y ? p - n : p;
            auto *out = output + size_t(y) * n;
            for (int x = 0; x < n; ++x) {
                const unsigned sum = prev[x] + 4 * (p[x] + p[2 * n + x]) + 6 * p[n + x] + p[3 * n + x];
                out[x] = (sum + 128) >> 8;
            }
        }
    });
}
} // namespace

Pyramid make_pyramid(int w, int h, const uint16_t *normalized_half_bits, uint32_t white_q24) {
    if (!normalized_half_bits || w < 32 || h < 32 || w % 2 || h % 2 || white_q24 < one)
        throw std::invalid_argument("Invalid pyramid input");
    const auto pads = halide_align::level_paddings({});
    Pyramid result;
    for (int i = 0; i < 5; ++i) {
        const int pad = pads[i];
        auto &p = result[i];
        p = Plane((w >> (i + 1)) + 2 * pad, (h >> (i + 1)) + 2 * pad);
        p.set_min(-pad, -pad);
        if (!i)
            decimate(w, h, normalized_half_bits, Encode(white_q24), p);
        else
            downsample(result[i - 1], p);
    }
    return result;
}
} // namespace intalign
