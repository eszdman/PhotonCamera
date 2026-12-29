#include "matcher.hpp"
#include "RawTasks.hpp"
#include "integer_align.h"
#include <algorithm>
#include <cstring>
#include <stdexcept>

namespace intalign {
namespace {
constexpr uint32_t one = 1u << 24;
// Reject unsupported metadata before conversion to Q32 or Q24.
uint32_t noise_q32(uint64_t bits) {
    if (bits >> 63)
        throw std::invalid_argument("negative noise");
    int exp = int(bits >> 52) - 1023;
    if (exp >= -1)
        throw std::invalid_argument("unsupported noise");
    if (exp < -33)
        return 0;
    int shift = 20 - exp;
    return uint32_t((((bits & ((1ull << 52) - 1)) | (1ull << 52)) + (1ull << (shift - 1))) >> shift);
}
uint32_t white_q24(uint32_t bits) {
    int exp = int(bits >> 23) - 127;
    if (exp < 0 || exp > 7)
        throw std::invalid_argument("unsupported layer multiplier");
    return ((bits & 0x7fffffu) | 0x800000u) << (exp + 1);
}
uint32_t isqrt64(uint64_t n) {
    uint64_t r = 0;
    for (int i = 31; i >= 0; --i) {
        uint64_t next = r | (1ull << i);
        if (next * next <= n)
            r = next;
    }
    return uint32_t(r);
}
// Encode a signed ratio rounded to binary16, expanded to binary32. The integer
// displacement and the Q11 remainder are both normal or zero for this grid.
uint32_t pack(int num, int den) {
    if (!num)
        return 0;
    unsigned n = unsigned(std::abs(num));
    int e = __builtin_clz(unsigned(den)) - __builtin_clz(n);
    if ((uint64_t(n) << std::max(0, -e)) < (uint64_t(den) << std::max(0, e)))
        --e;
    if (e < -14 || e > 0)
        throw std::runtime_error("unrepresentable flow ratio");
    uint64_t scaled = uint64_t(n) << (10 - e);
    unsigned q = scaled / den, r = scaled % den;
    q += 2 * r > unsigned(den) || (2 * r == unsigned(den) && (q & 1));
    return (num < 0 ? 0x80000000u : 0u) | ((uint32_t(126 + e) << 23) + (q << 13));
}

// Keep the median field in L1 Q12 units until the last pass. A proposal
// copies an existing displacement, never extrapolates beyond the search range.
constexpr int texel = 1 << 12;
struct Motion {
    int axis[2];
};
int distance(Motion a, Motion b) {
    return std::max(std::abs(a.axis[0] - b.axis[0]), std::abs(a.axis[1] - b.axis[1]));
}

// Score only the center 8x8 of a 16x16 tile. Round to 1/16 texel for
// bilinear sampling, not for the vector passed to the merge. Guides are Q3.
int centerSad(const uint16_t *ref, const uint16_t *alt, int stride, Motion v) {
    const int u = (v.axis[0] + 128) >> 8, w = (v.axis[1] + 128) >> 8;
    const int dx = u & 15, dy = w & 15;
    alt += (u >> 4) + stride * (w >> 4);
    int sum = 0;
    for (int y = 0; y < 8; ++y) {
        for (int x = 0; x < 8; ++x) {
            const int top = alt[x] * (16 - dx) + alt[x + 1] * dx;
            const int bottom = alt[stride + x] * (16 - dx) + alt[stride + x + 1] * dx;
            const int sample = (top * (16 - dy) + bottom * dy + 128) >> 8;
            sum += std::abs(ref[x] - sample);
        }
        ref += stride;
        alt += stride;
    }
    return sum;
}

Motion rescue(const uint16_t *ref, const uint16_t *alt, int stride, const Motion *field, int nx, int ny,
              int x, int y, int radius) {
    const Motion original = field[y * nx + x];
    // Reject scores that would rely on mirrored pixels outside the tiled area.
    auto visible = [&](Motion v) {
        const int left = 8 * x + 4 + (v.axis[0] >> 12), top = 8 * y + 4 + (v.axis[1] >> 12);
        return left >= 0 && top >= 0 && left + 8 < (nx + 1) * 8 && top + 8 < (ny + 1) * 8;
    };
    if (!visible(original))
        return original;
    Motion best = original;
    int limit = -1;
    for (int j = y - radius; j <= y + radius; j += radius) {
        if (j < 0 || j >= ny)
            continue;
        for (int i = x - radius; i <= x + radius; i += radius) {
            if (i < 0 || i >= nx || (i == x && j == y))
                continue;
            const Motion candidate = field[j * nx + i];
            if (distance(candidate, original) < texel / 2 || distance(candidate, best) < texel / 8 ||
                !visible(candidate))
                continue;
            // Pay for SAD only across a disagreement of >= 2 RAW pixels.
            // Require 12.5% improvement plus one Q3 count per site.
            if (limit < 0) {
                limit = centerSad(ref, alt, stride, original) * 7 / 8 - 64;
                if (limit <= 0)
                    return original;
            }
            const int cost = centerSad(ref, alt, stride, candidate);
            if (cost < limit) {
                best = candidate;
                limit = cost;
            }
        }
    }
    return best;
}
} // namespace
std::vector<float> estimate(Pyramid &b, int w, int h, const uint16_t *pixels, uint32_t multiplier_bits,
                            uint64_t shot_bits, uint64_t read_bits) {
    uint32_t shot = noise_q32(shot_bits), read = noise_q32(read_bits);
    uint32_t white = white_q24(multiplier_bits);
    uint64_t exp = ((1ull << 48) + white / 2) / white;
    uint32_t ns = shot + ((shot * exp + (one >> 1)) >> 24);
    uint32_t no = read + ((read * ((exp * exp + (one >> 1)) >> 24) + (one >> 1)) >> 24);
    // 0.5*sqrt(noise_o) + 0.25*noise_s, in sum-of-squares units.
    uint64_t floor_q32 = (isqrt64(uint64_t(no) << 32) >> 1) + (ns >> 2);
    uint32_t signal_floor = (floor_q32 * 66585600 + (1ull << 31)) >> 32;
    auto a = make_pyramid(w, h, pixels, white);
    const int nx = (w / 4 - 16) / 8 + 1, ny = (h / 4 - 16) / 8 + 1;
    Halide::Runtime::Buffer<int32_t> field(2, nx, ny);
    if (integer_align(b[1], b[2], b[3], b[4], a[1], a[2], a[3], a[4], ns, no, signal_floor, field))
        throw std::runtime_error("integer Halide alignment failed");
    std::vector<Motion> current(size_t(nx) * ny), next(current.size());
    const auto &input = field;
    photon::esd4d::forRawChunks(ny, 1, [&](int begin, int end) {
        for (int y = begin; y < end; ++y)
            for (int x = 0; x < nx; ++x)
                for (int c = 0; c < 2; ++c) {
                    int v[9], k = 0;
                    for (int j = -1; j <= 1; ++j)
                        for (int i = -1; i <= 1; ++i)
                            v[k++] = input(c, std::clamp(x + i, 0, nx - 1), std::clamp(y + j, 0, ny - 1));
                    std::nth_element(v, v + 4, v + 9);
                    current[y * nx + x].axis[c] = v[4];
                }
    });
    // Synchronous sparse passes: each row reads only the preceding field.
    // Both L1 planes have the same contiguous, padded pyramid layout.
    const int stride = b[1].dim(1).stride();
    const auto *ref = &b[1](4, 4), *alt = &a[1](4, 4);
    for (int radius : {1, 4, 16, 1}) {
        photon::esd4d::forRawChunks(ny, 1, [&](int begin, int end) {
            for (int y = begin; y < end; ++y)
                for (int x = 0; x < nx; ++x) {
                    const int offset = 8 * (y * stride + x);
                    next[y * nx + x] = rescue(ref + offset, alt + offset, stride, current.data(), nx, ny, x, y, radius);
                }
        });
        current.swap(next);
    }
    std::vector<float> result(current.size() * 4);
    for (size_t i = 0; i < current.size(); ++i)
        for (int c = 0; c < 2; ++c) {
            // Q12 L1 -> Q11 packed RAW/2. Floor even for negative displacements.
            const int v = current[i].axis[c], whole = v >> 11;
            const auto integral = pack(whole, (c ? h : w) / 2), fraction = pack(v - whole * 2048, 2048);
            std::memcpy(&result[i * 4 + c], &integral, sizeof(integral));
            std::memcpy(&result[i * 4 + c + 2], &fraction, sizeof(fraction));
        }
    return result;
}
} // namespace intalign
