//
// Created by eszdman on 19.11.2026.
//

#include "Bayer.hpp"
#include "RawTasks.hpp"
#include "halfConvert.h"
#include "normalizeRaw.hpp"
#include "packedRaw.hpp"
#include <cstring>
#include <algorithm>
#include <cmath>
#include <stdexcept>

namespace photon::esd4d {
float halfValue(std::uint16_t h) {
    int exp = (h >> 10) & 31;
    if (exp == 31)
        return (h & 1023) ? NAN : (h & 0x8000 ? -INFINITY : INFINITY);
    if (!exp) {
        float v = float(h & 1023) * 0x1p-24f;
        return h & 0x8000 ? -v : v;
    }
    const std::uint32_t raw = (std::uint32_t(h & 0x8000) << 16) |
                              (std::uint32_t(exp + 112) << 23) | (std::uint32_t(h & 1023) << 13);
    float v;
    std::memcpy(&v, &raw, sizeof(v));
    return v;
}
namespace {
// Equivalent to converting to float, clamping to [0,1], then converting back.
std::uint16_t clampHalf(std::uint16_t bits) {
    if (bits <= 0x3c00 || bits == 0x8000)
        return bits;
    if ((bits & 0x7fff) > 0x7c00)
        return f32ToF16(NAN);
    return bits & 0x8000 ? 0 : 0x3c00;
}

std::uint32_t packPair(std::uint16_t left, std::uint16_t right) {
    return clampHalf(left) | (std::uint32_t(clampHalf(right)) << 16);
}

#if defined(__aarch64__) && defined(__AARCH64EL__)
// Stage 128 half samples (four cache lines) before writing each full block.
constexpr int lineBytes = 64;
constexpr int blockSamples = 128;
constexpr int blockLines = blockSamples * sizeof(std::uint16_t) / lineBytes;
int bytesToLine(const void* dst) {
    return -reinterpret_cast<std::uintptr_t>(dst) & (lineBytes - 1);
}

void clampLine(uint16x8x4_t& line) {
    const auto a = vmaxq_u16(line.val[0], line.val[1]);
    const auto b = vmaxq_u16(line.val[2], line.val[3]);
    if (vmaxvq_u16(vmaxq_u16(a, b)) <= 0x3c00) return;
    // Match clampHalf, including negative zero and canonical NaNs, before storing.
    for (auto& v : line.val) {
        const auto magnitude = vandq_u16(v, vdupq_n_u16(0x7fff));
        const auto negative = vcgtq_u16(v, vdupq_n_u16(0x8000));
        auto value = vbicq_u16(vminq_u16(v, vdupq_n_u16(0x3c00)), negative);
        value = vbslq_u16(vceqq_u16(v, vdupq_n_u16(0x8000)), v, value);
        v = vbslq_u16(vcgtq_u16(magnitude, vdupq_n_u16(0x7c00)), vdupq_n_u16(f32ToF16(NAN)), value);
    }
}

uint16x8x4_t unpackLine(uint16x8x4_t line, const std::uint32_t* next, int row) {
    if (next) {
        // Skip the replicated left edge and pull in one pixel from the next quad.
        for (int i = 0; i < 3; ++i)
            line.val[i] = vextq_u16(line.val[i], line.val[i + 1], 1);
        line.val[3] = vextq_u16(line.val[3], vdupq_n_u16(std::uint16_t(next[row])), 1);
    }
    clampLine(line);
    return line;
}
#endif

void packUnitExposure(const Sensor& s, const Geometry& g, const std::uint16_t* pixels,
                      std::uint32_t* dst) {
    for (int y = 0; y < g.rawHalfHeight + g.shiftY; ++y) {
        const int sy = 2 * y - g.shiftY;
        const auto* top = pixels + std::size_t(std::max(sy, 0)) * s.width;
        const auto* bottom = pixels + std::size_t(std::min(sy + 1, s.height - 1)) * s.width;
        if (g.shiftX) {
            *dst++ = packPair(top[0], top[0]);
            *dst++ = packPair(bottom[0], bottom[0]);
        }
        int x = g.shiftX;
        const int end = s.width - g.shiftX;
#if defined(__aarch64__) && defined(__AARCH64EL__)
        // A quad occupies eight bytes. Peel whole quads to align the bulk stores.
        const int prefix = std::min(end, x + bytesToLine(dst) / 8 * 2);
        for (; x < prefix; x += 2) {
            *dst++ = packPair(top[x], top[x + 1]);
            *dst++ = packPair(bottom[x], bottom[x + 1]);
        }
        auto packLine = [&](int col) {
            uint16x8x4_t samples{{vld1q_u16(top + col), vld1q_u16(bottom + col),
                                  vld1q_u16(top + col + 8), vld1q_u16(bottom + col + 8)}};
            clampLine(samples);
            uint32x4x4_t line;
            for (int i = 0; i < 4; i += 2) {
                const auto a = vreinterpretq_u32_u16(samples.val[i]);
                const auto b = vreinterpretq_u32_u16(samples.val[i + 1]);
                line.val[i] = vzip1q_u32(a, b);
                line.val[i + 1] = vzip2q_u32(a, b);
            }
            return line;
        };
        constexpr int cols = blockSamples / 2;
        for (; x + cols <= end; x += cols, dst += cols) {
            alignas(lineBytes) uint32x4x4_t block[blockLines];
            for (int i = 0; i < blockLines; ++i) block[i] = packLine(x + i * 16);
            for (int i = 0; i < blockLines; ++i) vst1q_u32_x4(dst + i * 16, block[i]);
        }
        for (; x + 16 <= end; x += 16, dst += 16)
            vst1q_u32_x4(dst, packLine(x));
#endif
        for (; x < end; x += 2) {
            *dst++ = packPair(top[x], top[x + 1]);
            *dst++ = packPair(bottom[x], bottom[x + 1]);
        }
        if (g.shiftX) {
            *dst++ = packPair(top[s.width - 1], top[s.width - 1]);
            *dst++ = packPair(bottom[s.width - 1], bottom[s.width - 1]);
        }
    }
}

#if defined(__aarch64__)
float32x4_t expandNormalizedHalf(uint16x4_t h) {
    const auto bits = vmovl_u16(h);
    const auto normals = vaddq_u32(vshlq_n_u32(bits, 13), vdupq_n_u32(112u << 23));
    // Integer expansion preserves subnormal input even with FP16 flush-to-zero enabled.
    return vbslq_f32(vcltq_u32(bits, vdupq_n_u32(1024)), vcvtq_n_f32_u32(bits, 24),
                     vreinterpretq_f32_u32(normals));
}

bool fourLuma(const std::uint32_t* quads, float* out) {
    const auto rows = vld2q_u32(quads);
    const auto largest = vmaxq_u16(vreinterpretq_u16_u32(rows.val[0]), vreinterpretq_u16_u32(rows.val[1]));
    if (vmaxvq_u16(largest) > 0x3c00) return false;
    auto sum = vaddq_f32(expandNormalizedHalf(vmovn_u32(rows.val[0])),
                         expandNormalizedHalf(vshrn_n_u32(rows.val[0], 16)));
    sum = vaddq_f32(sum, expandNormalizedHalf(vmovn_u32(rows.val[1])));
    sum = vaddq_f32(sum, expandNormalizedHalf(vshrn_n_u32(rows.val[1], 16)));
    auto bits = vreinterpretq_u32_f32(vsqrtq_f32(vmulq_n_f32(sum, 0.25f)));
    // sqrt(minimum positive half / 4) = 2^-13. All nonzero results are normal
    // halves, so rounding away 13 mantissa bits gives the exact FP16 round trip.
    auto odd = vandq_u32(vshrq_n_u32(bits, 13), vdupq_n_u32(1));
    bits = vaddq_u32(vaddq_u32(bits, odd), vdupq_n_u32(0xfff));
    vst1q_f32(out, vreinterpretq_f32_u32(vbicq_u32(bits, vdupq_n_u32(0x1fff))));
    return true;
}
#endif

void validatePacked(const Geometry& g, std::size_t words) {
    if (g.rawHalfWidth <= 0 || g.rawHalfHeight <= 0 || g.shiftX < 0 || g.shiftX > 1 || g.shiftY < 0 ||
        g.shiftY > 1 ||
        (std::uint64_t(g.rawHalfWidth) + g.shiftX) * (std::uint64_t(g.rawHalfHeight) + g.shiftY) * 2 !=
            words)
        throw std::invalid_argument("Packed CFA extent mismatch");
}
} // namespace

Geometry geometryFor(const Sensor& s) {
    if (s.cfa < 0 || s.cfa > 3 || std::int64_t(s.width) * s.height > INT32_MAX || s.width <= 0 ||
        s.height <= 0 || (s.width % 2) || (s.height % 2))
        throw std::invalid_argument("Expected positive even Bayer dimensions");
    int x = s.cfa == 1, y = s.cfa == 2;
    int w = s.width / 2 + x, h = s.height / 2 + y;
    return {s.width / 2, s.height / 2, x, y, 2 * ((w + 3) / 4), (h + 1) / 2};
}

std::size_t checkedPackedSamples(const Sensor& s, const std::uint8_t* data, std::size_t bytes, unsigned bits) {
    geometryFor(s);
    const auto count = std::size_t(s.width) * s.height;
    if (bits < 1 || bits > 16 || !data || bytes < (std::uint64_t(count) * bits + 7) / 8)
        throw std::invalid_argument("Invalid packed RAW plane");
    return count;
}

std::vector<std::uint16_t> unpackSensorBits(const Sensor& s, const std::uint8_t* data, std::size_t bytes,
                                            unsigned bits) {
    const auto count = checkedPackedSamples(s, data, bytes, bits);
    std::vector<std::uint16_t> output(count);
    photon::unpackSensorSamples(data, output.data(), int(count), bits);
    return output;
}

namespace {
#if defined(__aarch64__) && defined(__ARM_NEON) && defined(__AARCH64EL__)
template<unsigned bits, bool fullRange>
void decodeCameraNormalizedRow(const std::uint8_t* src, std::uint16_t* dst, int width, const float* black, float white) {
    const float a = photon::inverseRawRange(white, black[0]);
    const float b = photon::inverseRawRange(white, black[1]);
    const float32x4_t pedestal = {black[0], black[1], black[0], black[1]};
    const float32x4_t scale = {a, b, a, b};
    auto normalize = [&](uint16x8_t raw) {
        if constexpr (fullRange) {
            // Integral black and white >= every code: saturating subtraction
            // is exact and neither FP clamp is needed before rounding to half.
            const auto bl = vmovn_u32(vcvtq_u32_f32(pedestal));
            const auto delta = vqsubq_u16(raw, vcombine_u16(bl, bl));
            auto half = [&](uint16x4_t v) {
                return f32x4ToF16x4(vmulq_f32(vcvtq_f32_u32(vmovl_u16(v)), scale));
            };
            return vcombine_u16(half(vget_low_u16(delta)), half(vget_high_u16(delta)));
        }
        return photon::normalizeRaw8(raw, pedestal, scale);
    };
    // Android RAW groups are complete at four-pixel boundaries. AArch64 permits
    // unaligned vector stores, so a full-width row needs no scalar prefix.
    constexpr int lineInput = 32 * bits / 8;
    int remaining = width;
    auto decodeLine = [&](const std::uint8_t* p) {
        const auto lo = photon::unpackCamera16<bits>(p);
        const auto hi = photon::unpackCamera16<bits>(p + lineInput / 2);
        return uint16x8x4_t{{normalize(lo.val[0]), normalize(lo.val[1]),
                             normalize(hi.val[0]), normalize(hi.val[1])}};
    };
    // Let the compiler pair adjacent stores directly from registers instead of
    // spilling decoded lines to a stack block before copying them to the plane.
    for (; remaining >= 32; remaining -= 32, src += lineInput, dst += 32) {
        const auto result = decodeLine(src);
        for (int j = 0; j < 4; ++j) vst1q_u16(dst + j * 8, result.val[j]);
    }
    if (remaining >= 16) {
        const auto raw = photon::unpackCamera16<bits>(src);
        vst1q_u16(dst, normalize(raw.val[0]));
        vst1q_u16(dst + 8, normalize(raw.val[1]));
        src += lineInput / 2;
        dst += 16;
        remaining -= 16;
    }
    if (remaining) {
        std::uint16_t samples[16];
        photon::decodeCameraRow<bits>(src, samples, remaining);
        for (int i = 0; i < remaining; ++i)
            dst[i] = photon::normalizeSample(samples[i], black[i & 1], (i & 1) ? b : a);
    }
}

template<unsigned bits>
auto cameraDecoder(const Sensor& s) {
    constexpr float maxCode = (1u << bits) - 1;
    const bool fullRange = s.white >= maxCode && std::all_of(s.black.begin(), s.black.end(),
            [](float b) { return b >= 0 && b <= maxCode && b == std::trunc(b); });
    return fullRange ? decodeCameraNormalizedRow<bits, true> : decodeCameraNormalizedRow<bits, false>;
}
#endif
} // namespace

std::vector<std::uint16_t> unpackNormalizedRaw(const Sensor& s, const std::uint8_t* data, std::size_t bytes,
                                               unsigned bits, std::vector<std::uint16_t> output, bool parallelRows) {
    const auto count = checkedPackedSamples(s, data, bytes, bits);
    // Zero-initialize fresh storage once; same-size recycled planes are untouched.
    output.resize(count);
#if defined(__aarch64__) && defined(__ARM_NEON) && defined(__AARCH64EL__)
    if (photon::isCameraRaw(bits) && s.width % 4 == 0) {
        const auto decode = bits == 10 ? cameraDecoder<10>(s) :
                            bits == 12 ? cameraDecoder<12>(s) : cameraDecoder<14>(s);
        // Smaller chunks (32 rows at 4096) reduce waits for slower cores.
        // Preserve the global CFA phase even when a chunk starts on an odd row.
        const int rows = parallelRows && count >= (1 << 20) ? std::max(1, (1 << 17) / s.width) : s.height;
        auto* dst = output.data();
        forRawChunks(s.height, rows, [&](int begin, int end) {
            for (int y = begin; y < end; ++y) {
                const auto* black = s.black.data() + 2 * (y & 1);
                const auto offset = std::size_t(y) * s.width;
                decode(data + offset * bits / 8, dst + offset, s.width, black, s.white);
            }
        });
        return output;
    }
#endif
    photon::unpackSensorSamples(data, output.data(), static_cast<int>(count), bits);
    photon::normalizeRawPlane(output.data(), output.data(), s.width, s.height, s.white, s.black.data());
    return output;
}

void normalizeBayer(const Sensor& s, std::vector<std::uint16_t>& pixels, SampleFormat format) {
    geometryFor(s);
    if (std::uint64_t(s.width) * s.height != pixels.size())
        throw std::invalid_argument("Incorrect RAW plane size");
    if (format == SampleFormat::NormalizedF16) {
        for (auto bits : pixels)
            if (bits > 0x3c00 && bits != 0x8000)
                throw std::invalid_argument("Expected normalized half-float samples in [0,1]");
        return;
    }
    photon::normalizeRawPlane(pixels.data(), pixels.data(), s.width, s.height, s.white, s.black.data());
}

namespace {
Geometry frameGeometry(const Sensor& s, const std::vector<std::uint16_t>& pixels, float exposure) {
    auto g = geometryFor(s);
    if (std::uint64_t(s.width) * s.height != pixels.size() || !std::isfinite(exposure) || exposure <= 0)
        throw std::invalid_argument("Invalid sensor frame");
    return g;
}

void writeQuads(const Sensor& s, const Geometry& g, const std::vector<std::uint16_t>& pixels,
                SampleFormat format, float exposure, std::uint32_t* packed) {
    const int w = g.rawHalfWidth + g.shiftX, h = g.rawHalfHeight + g.shiftY;
    if (format == SampleFormat::NormalizedF16 && exposure == 1) {
        packUnitExposure(s, g, pixels.data(), packed);
        return;
    }
    std::array<float, 4> inv{};
    for (int c = 0; c < 4; ++c)
        inv[c] = 1 / std::max(s.white - s.black[c], 1.f);
    for (int y = 0; y < h; ++y)
        for (int x = 0; x < w; ++x) {
            for (int c = 0; c < 4; ++c) {
                int sx = std::clamp(2 * x - g.shiftX + (c & 1), 0, s.width - 1);
                int sy = std::clamp(2 * y - g.shiftY + c / 2, 0, s.height - 1);
                int site = 2 * (sy % 2) + (sx % 2);
                auto bits = pixels[std::size_t(sy) * s.width + sx];
                if (format == SampleFormat::SensorU16)
                    bits = f32ToF16(std::clamp((bits - s.black[site]) * inv[site], 0.f, 1.f));
                auto value = exposure == 1 && bits <= 0x3c00
                                 ? bits
                                 : f32ToF16(std::clamp(halfValue(bits), 0.f, 1.f) * exposure);
                auto& word = packed[(std::size_t(y) * w + x) * 2 + c / 2];
                if ((c & 1) == 0)
                    word = value;
                else
                    word |= std::uint32_t(value) << 16;
            }
        }
}

} // namespace

PackedQuads packBayer(const Sensor& s, const std::vector<std::uint16_t>& pixels, SampleFormat format,
                      float exposure) {
    auto g = frameGeometry(s, pixels, exposure);
    PackedQuads packed(std::size_t(g.rawHalfWidth + g.shiftX) * (g.rawHalfHeight + g.shiftY) * 2);
    writeQuads(s, g, pixels, format, exposure, packed.data());
    return packed;
}

void packBayerInto(const Sensor& s, const std::vector<std::uint16_t>& pixels, SampleFormat format,
                   float exposure, std::uint32_t* packed, std::size_t words) {
    auto g = frameGeometry(s, pixels, exposure);
    if (!packed || words != std::size_t(g.rawHalfWidth + g.shiftX) * (g.rawHalfHeight + g.shiftY) * 2)
        throw std::invalid_argument("Invalid Bayer packing destination");
    writeQuads(s, g, pixels, format, exposure, packed);
}

std::vector<std::uint16_t> unpackBayer(const Geometry& g, const PackedQuads& packed) {
    return unpackBayer(g, packed.data(), packed.size());
}

std::vector<std::uint16_t> unpackBayer(const Geometry& g, const std::uint32_t* packed, std::size_t words,
                                       std::vector<std::uint16_t> out) {
    validatePacked(g, words);
    if (!packed) throw std::invalid_argument("Missing packed Bayer data");
    const int width = 2 * g.rawHalfWidth, height = 2 * g.rawHalfHeight;
    const int pitch = g.rawHalfWidth + g.shiftX;
    out.resize(std::size_t(width) * height);
    for (int y = 0; y < height; ++y) {
        const int sy = y + g.shiftY;
        const int rowInQuad = sy % 2;
        const auto* quad = packed + std::size_t(sy / 2) * pitch * 2;
        auto* dst = out.data() + std::size_t(y) * width;
#if defined(__aarch64__) && defined(__AARCH64EL__)
        // Decode both rows from the same loads. The first/last unpaired rows
        // of a vertically shifted CFA fall through to the edge path below.
        if (!rowInQuad && y + 1 < height) {
            auto pixel = [&](int x) {
                const int sx = x + g.shiftX;
                const auto* q = quad + (sx / 2) * 2;
                dst[x] = clampHalf(std::uint16_t(q[0] >> (16 * (sx & 1))));
                dst[width + x] = clampHalf(std::uint16_t(q[1] >> (16 * (sx & 1))));
            };
            int x = 0;
            const int prefix = std::min(width, bytesToLine(dst) / 2);
            for (; x < prefix; ++x) pixel(x);
            struct LinePair { uint16x8x4_t top, bottom; };
            auto decodePair = [&](int col) {
                uint16x8x4_t top, bottom;
                for (int i = 0; i < 4; ++i) {
                    const auto rows = vld2q_u32(quad + col + 8 * i);
                    top.val[i] = vreinterpretq_u16_u32(rows.val[0]);
                    bottom.val[i] = vreinterpretq_u16_u32(rows.val[1]);
                }
                const auto* next = g.shiftX ? quad + col + 32 : nullptr;
                return LinePair{unpackLine(top, next, 0), unpackLine(bottom, next, 1)};
            };
            constexpr int cols = blockSamples / 2;
            for (; x + cols <= width; x += cols) {
                alignas(lineBytes) LinePair block[blockLines / 2];
                for (int i = 0; i < blockLines / 2; ++i) block[i] = decodePair(x + i * 32);
                for (int i = 0; i < blockLines / 2; ++i) vst1q_u16_x4(dst + x + i * 32, block[i].top);
                for (int i = 0; i < blockLines / 2; ++i) vst1q_u16_x4(dst + width + x + i * 32, block[i].bottom);
            }
            if (x + 32 <= width) {
                const auto pair = decodePair(x);
                vst1q_u16_x4(dst + x, pair.top);
                vst1q_u16_x4(dst + width + x, pair.bottom);
                x += 32;
            }
            for (; x < width; ++x) pixel(x);
            ++y;
            continue;
        }
#endif
        // A shifted CFA row starts and ends halfway through a packed pair.
        if (g.shiftX) {
            *dst++ = clampHalf(std::uint16_t(quad[rowInQuad] >> 16));
            quad += 2;
        }
        int pairs = g.rawHalfWidth - g.shiftX;
        for (; pairs > 0; --pairs, quad += 2) {
            const auto word = quad[rowInQuad];
            *dst++ = clampHalf(std::uint16_t(word));
            *dst++ = clampHalf(std::uint16_t(word >> 16));
        }
        if (g.shiftX) *dst = clampHalf(std::uint16_t(quad[rowInQuad]));
    }
    return out;
}

std::vector<std::uint16_t> prewarpBayer(const Sensor& sensor, const std::vector<std::uint16_t>& in,
                                        const std::array<float, 9>& m) {
    auto g = geometryFor(sensor);
    if (std::uint64_t(sensor.width) * sensor.height != in.size())
        throw std::invalid_argument("Invalid Bayer prewarp input");
    std::vector<std::uint16_t> out(in.size());
    for (int y = 0; y < sensor.height; ++y)
        for (int x = 0; x < sensor.width; ++x) {
            float z = m[2] * x + m[5] * y + m[8];
            float u = ((m[0] * x + m[3] * y + m[6]) / z - (x & 1)) * .5f;
            float v = ((m[1] * x + m[4] * y + m[7]) / z - (y & 1)) * .5f;
            if (!std::isfinite(u) || !std::isfinite(v))
                throw std::invalid_argument("Invalid gyro projection");
            u = std::clamp(u, 0.f, float(g.rawHalfWidth - 1));
            v = std::clamp(v, 0.f, float(g.rawHalfHeight - 1));
            int ix = int(u), iy = int(v);
            auto row = [&](int sy) {
                auto offset = std::size_t(2 * sy + (y & 1)) * sensor.width + (x & 1);
                float a = halfValue(in[offset + 2 * ix]),
                      b = halfValue(in[offset + 2 * std::min(ix + 1, g.rawHalfWidth - 1)]);
                return a + (u - ix) * (b - a);
            };
            float top = row(iy), bottom = row(std::min(iy + 1, g.rawHalfHeight - 1));
            out[std::size_t(y) * sensor.width + x] = f32ToF16(top + (v - iy) * (bottom - top));
        }
    return out;
}

std::vector<float> kernelLuma(const Geometry& g, const PackedQuads& image) {
    validatePacked(g, image.size());
    int w = g.rawHalfWidth + g.shiftX, h = g.rawHalfHeight + g.shiftY, pitch = kernelLumaWidth(g);
    std::vector<float> out(std::size_t(pitch) * h);
    for (int y = 0; y < h; ++y) {
        const auto* row = image.data() + std::size_t(y) * w * 2;
        auto* dst = out.data() + std::size_t(y) * pitch;
        int x = 0;
        while (x < w) {
#if defined(__aarch64__)
            if (x + 4 <= w && fourLuma(row + 2 * x, dst + x)) {
                x += 4;
                continue;
            }
#endif
            float sum = 0;
            const auto* quad = row + 2 * x;
            for (int c = 0; c < 4; ++c)
                sum += halfValue(std::uint16_t(quad[c / 2] >> (16 * (c % 2))));
            dst[x++] = halfValue(f32ToF16(std::sqrt(sum * 0.25f)));
        }
        std::fill(dst + w, dst + pitch, dst[w - 1]);
    }
    return out;
}
} // namespace photon::esd4d
