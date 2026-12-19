//
// Created by eszdman on 19.11.2026.
//

#pragma once
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#if defined(__aarch64__) && defined(__ARM_NEON) && defined(__AARCH64EL__)
#include <arm_neon.h>
#endif

namespace photon {
inline bool isCameraRaw(unsigned bits) {
    return bits == 10 || bits == 12 || bits == 14;
}

// Android stores one high byte per pixel followed by the group's low bits,
// least significant pixel first. Only the generic buffer API needs short tails.
template<unsigned bits>
inline bool packCameraGroups(const uint16_t* src, uint8_t* dst, int pixels) {
    constexpr int group = bits == 12 ? 2 : 4;
    constexpr unsigned shift = bits - 8;
    while (pixels > 0) {
        const int n = pixels < group ? pixels : group;
        uint32_t low = 0;
        for (int i = 0; i < n; ++i) {
            const uint16_t value = *src++;
            if (value >= (1u << bits)) return false;
            *dst++ = value >> shift;
            low |= (value & ((1u << shift) - 1)) << (shift * i);
        }
        for (unsigned i = 0; i < n * shift; i += 8) *dst++ = low >> i;
        pixels -= n;
    }
    return true;
}

inline bool packRaw10(const uint16_t* src, uint8_t* dst, int pixels) {
#if defined(__aarch64__) && defined(__ARM_NEON) && defined(__AARCH64EL__)
    const int8x16_t shifts = {0,2,4,6, 0,2,4,6, 0,2,4,6, 0,2,4,6};
    const uint8x16_t first = {0,1,2,3,16, 4,5,6,7,17, 8,9,10,11,18, 12};
    const uint8x8_t last = {13,14,15,19, 0,0,0,0};
    uint16x8_t seen = vdupq_n_u16(0);
    for (; pixels >= 16; pixels -= 16, src += 16, dst += 20) {
        const auto a = vld1q_u16(src), b = vld1q_u16(src + 8);
        seen = vorrq_u16(seen, vorrq_u16(a, b));
        const auto high = vshrn_high_n_u16(vshrn_n_u16(a, 2), b, 2);
        auto low = vandq_u8(vmovn_high_u16(vmovn_u16(a), b), vdupq_n_u8(3));
        low = vshlq_u8(low, shifts);
        low = vpaddq_u8(low, low);
        low = vpaddq_u8(low, low);
        const uint8x16x2_t bytes = {{high, low}};
        vst1q_u8(dst, vqtbl2q_u8(bytes, first));
        const uint32_t tail = vget_lane_u32(vreinterpret_u32_u8(vqtbl2_u8(bytes, last)), 0);
        memcpy(dst + 16, &tail, sizeof(tail));
    }
    if (vmaxvq_u16(seen) > 1023) return false;
#endif
    return packCameraGroups<10>(src, dst, pixels);
}

inline bool packRaw12(const uint16_t* src, uint8_t* dst, int pixels) {
#if defined(__aarch64__) && defined(__ARM_NEON) && defined(__AARCH64EL__)
    uint16x8_t seen = vdupq_n_u16(0);
    for (; pixels >= 16; pixels -= 16, src += 16, dst += 24) {
        const auto pairs = vld2q_u16(src);
        const auto a = pairs.val[0], b = pairs.val[1];
        seen = vorrq_u16(seen, vorrq_u16(a, b));
        const auto low = vsli_n_u8(vmovn_u16(a), vmovn_u16(b), 4);
        const uint8x8x3_t groups = {{vshrn_n_u16(a, 4), vshrn_n_u16(b, 4), low}};
        vst3_u8(dst, groups);
    }
    if (vmaxvq_u16(seen) > 4095) return false;
#endif
    return packCameraGroups<12>(src, dst, pixels);
}

inline bool packCameraRaw(const uint16_t* src, uint8_t* dst, int pixels, unsigned bits) {
    if (bits == 10) return packRaw10(src, dst, pixels);
    if (bits == 12) return packRaw12(src, dst, pixels);
    // Explicit buffer conversions only. Capture never repacks RAW_SENSOR to 14.
    return bits == 14 && packCameraGroups<14>(src, dst, pixels);
}

// Sparse reads on validated, even-by-even Bayer planes only.
inline uint16_t packedSensorSample(const uint8_t* packed, size_t index, unsigned bits) {
    if (bits == 10) {
        const auto* group = packed + (index / 4) * 5;
        const unsigned lane = index & 3;
        return (group[lane] << 2) | ((group[4] >> (lane * 2)) & 3);
    }
    if (bits == 12) {
        const auto* group = packed + (index / 2) * 3;
        const unsigned lane = index & 1;
        return (group[lane] << 4) | ((group[2] >> (lane * 4)) & 15);
    }
    if (bits == 14) {
        const auto* group = packed + (index / 4) * 7;
        const unsigned lane = index & 3;
        const unsigned low = group[4] | (group[5] << 8) | (group[6] << 16);
        return (group[lane] << 6) | ((low >> (lane * 6)) & 63);
    }
    const uint64_t bit = uint64_t(index) * bits;
    const auto* p = packed + bit / 8;
    const unsigned shift = bit & 7;
    uint32_t value = p[0];
    if (shift + bits > 8) value |= uint32_t(p[1]) << 8;
    if (shift + bits > 16) value |= uint32_t(p[2]) << 16;
    return (value >> shift) & ((1u << bits) - 1u);
}

// Contiguous LSB-first stream for other depths and legacy replay files.
inline void unpackScalar(const uint8_t* packed, uint16_t* out, int pixels, unsigned bits) {
    uint32_t acc = 0;
    unsigned accBits = 0;
    const uint32_t mask = (1u << bits) - 1u;
    for (int i = 0; i < pixels; ++i) {
        while (accBits < bits) {
            acc |= uint32_t(*packed++) << accBits;
            accBits += 8;
        }
        out[i] = acc & mask;
        acc >>= bits;
        accBits -= bits;
    }
}

#if defined(__aarch64__) && defined(__ARM_NEON) && defined(__AARCH64EL__)
inline uint16x8x2_t unpackRaw10x16(const uint8_t* group) {
    // Overlapping loads cover exactly 20 bytes. Gather each fifth byte
    // four times, then shift its low-bit pairs into their respective lanes.
    const uint8x16x2_t bytes = {{vld1q_u8(group), vld1q_u8(group + 4)}};
    const uint8x16_t highs = {0,1,2,3, 5,6,7,8, 10,11,12,13, 27,28,29,30};
    const uint8x16_t lows = {4,4,4,4, 9,9,9,9, 14,14,14,14, 31,31,31,31};
    const int8x16_t shifts = {0,-2,-4,-6, 0,-2,-4,-6, 0,-2,-4,-6, 0,-2,-4,-6};
    const auto high = vqtbl2q_u8(bytes, highs);
    const auto low = vshlq_u8(vqtbl2q_u8(bytes, lows), shifts);
    return {{vsliq_n_u16(vmovl_u8(vget_low_u8(low)), vmovl_u8(vget_low_u8(high)), 2),
             vsliq_n_u16(vmovl_high_u8(low), vmovl_high_u8(high), 2)}};
}

template<unsigned bits>
inline uint16x8x2_t unpackCamera16(const uint8_t* src) {
    static_assert(bits == 10 || bits == 12 || bits == 14, "Unsupported packed camera depth");
    if (bits == 10) return unpackRaw10x16(src);
    if (bits == 12) {
        const auto groups = vld3_u8(src);
        const auto low = vmovl_u8(groups.val[2]);
        const auto even = vsliq_n_u16(low, vmovl_u8(groups.val[0]), 4);
        const auto odd = vsliq_n_u16(vshrq_n_u16(low, 4), vmovl_u8(groups.val[1]), 4);
        return vzipq_u16(even, odd);
    }
    // RAW14: exactly 28 input bytes. Only lanes 1 and 2 straddle low bytes.
    const uint8x16x2_t bytes = {{vld1q_u8(src), vld1q_u8(src + 12)}};
    const uint8x16_t highs = {0,1,2,3, 7,8,9,10, 14,15,20,21, 25,26,27,28};
    const uint8x16_t first = {4,4,5,6, 11,11,12,13, 22,22,23,24, 29,29,30,31};
    const uint8x16_t next = {255,5,6,255, 255,12,13,255, 255,23,24,255, 255,30,31,255};
    const int8x16_t right = {0,-6,-4,-2, 0,-6,-4,-2, 0,-6,-4,-2, 0,-6,-4,-2};
    const int8x16_t left = {0,2,4,0, 0,2,4,0, 0,2,4,0, 0,2,4,0};
    const auto high = vqtbl2q_u8(bytes, highs);
    const auto low = vorrq_u8(vshlq_u8(vqtbl2q_u8(bytes, first), right),
                              vshlq_u8(vqtbl2q_u8(bytes, next), left));
    return {{vsliq_n_u16(vmovl_u8(vget_low_u8(low)), vmovl_u8(vget_low_u8(high)), 6),
             vsliq_n_u16(vmovl_high_u8(low), vmovl_high_u8(high), 6)}};
}
#endif

template<unsigned bits>
inline void decodeCameraRow(const uint8_t* src, uint16_t* dst, int pixels) {
#if defined(__aarch64__) && defined(__ARM_NEON) && defined(__AARCH64EL__)
    for (; pixels >= 16; pixels -= 16, src += bits * 2, dst += 16) {
        const auto values = unpackCamera16<bits>(src);
        vst1q_u16(dst, values.val[0]);
        vst1q_u16(dst + 8, values.val[1]);
    }
#endif
    constexpr int group = bits == 12 ? 2 : 4;
    constexpr unsigned shift = bits - 8;
    while (pixels > 0) {
        const int n = pixels < group ? pixels : group;
        uint32_t low = 0;
        for (unsigned i = 0; i < n * shift; i += 8) low |= uint32_t(src[n + i / 8]) << i;
        for (int i = 0; i < n; ++i)
            *dst++ = (uint16_t(src[i]) << shift) | ((low >> (shift * i)) & ((1u << shift) - 1));
        src += n + (n * shift + 7) / 8;
        pixels -= n;
    }
}

inline void unpackSensorSamples(const uint8_t* packed, uint16_t* out, int pixels, unsigned bits) {
    switch (bits) {
        case 10: return decodeCameraRow<10>(packed, out, pixels);
        case 12: return decodeCameraRow<12>(packed, out, pixels);
        case 14: return decodeCameraRow<14>(packed, out, pixels);
        default: return unpackScalar(packed, out, pixels, bits);
    }
}
} // namespace photon
