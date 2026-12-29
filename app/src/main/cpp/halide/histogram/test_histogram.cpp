// Portable public-API test: no graphics context, Android SDK, or Vulkan loader.
#include "photon_histogram.hpp"
#include <algorithm>
#include <array>
#include <cmath>
#include <iostream>

// Check integer binning against a floating-point reference at every FP16 code,
// including both sides of each bin boundary and non-finite values.
static bool previewBins() {
    std::array<uint16_t, 4 * 256> pixels{};
    for (int hi = 0; hi < 256; ++hi) {
        std::array<uint32_t, 3 * 256> expected{}, actual{};
        for (int x = 0; x < 256; ++x) {
            int bits = hi * 256 + x;
            int e = (bits >> 10) & 31, m = bits & 1023;
            double value = std::ldexp(e ? 1.0 + m / 1024.0 : m / 1024.0, (e ? e : 1) - 15);
            int bin = hi >= 128 || (e == 31 && m) ? 0 : std::min(255, int(value * 256));
            for (int c = 0; c < 3; ++c) {
                pixels[x * 4 + c] = uint16_t(bits);
                ++expected[c * 256 + bin];
            }
        }
        if (photon::histogram::preview16f(pixels.data(), 256, 1, sizeof(pixels), actual.data()) ||
            actual != expected) return false;
    }
    return true;
}

// The exposure meter must not change a single bin at truncation boundaries.
// Exercise both the ARM64 vector path and the portable Halide fallback with
// the same data, including duplicate lanes, lens falloff and clipped whites.
static bool meterBins() {
    constexpr int pixels = 320 * 240;
    static std::array<uint16_t, 4 * pixels + 1> storage;
    auto* grid = storage.data() + 1; // Only half-word alignment is required.
    auto decode = [](uint16_t bits) {
        int e = bits >> 10, m = bits & 1023;
        return std::ldexp(float(e ? 1024 + m : m), (e ? e : 1) - 25);
    };
    for (int i = 0; i < pixels; ++i) {
        // Leave one block flat so repeated hits must accumulate, not overwrite.
        if (i < 8192) continue;
        for (int c = 0; c < 3; ++c) grid[4*i+c] = (i * (2*c+1) + 977*c) % 0x5401;
        grid[4*i+3] = i % 7 ? 0x3c00 + (i * 31) % 0x1801 : 0x3c00;
    }
    for (int bins : {16, 257, 1024, 16384}) {
        static std::array<uint32_t, 3 * 16384 + 1> expected, actual;
        actual.fill(0xdeadbeef);
        expected = actual;
        std::fill_n(expected.data(), 3 * bins, 0u);
        const std::array<float, 3> scale{float(bins - 1), bins * 1.375f, bins * 0.8125f};
        for (int i = 0; i < pixels; ++i) {
            const float lens = std::max(1.f, decode(grid[4*i+3]));
            for (int c = 0; c < 3; ++c) {
                const float scaled = decode(grid[4*i+c]) * scale[c];
                ++expected[c * bins + std::min(bins - 1, int(scaled / lens))];
            }
        }
        if (photon::histogram::meterPreview(grid, bins, scale, actual.data()) || actual != expected) {
            std::cerr << "Exposure meter mismatch at " << bins << " bins\n";
            return false;
        }
    }
    return true;
}

int main() {
    if (!previewBins() || !meterBins()) return 1;
    using namespace photon::histogram;
    constexpr int w = 8, h = 10, bytePitch = 35, halfPitch = 36;
    constexpr int sceneW = 3, sceneH = 4, scenePitch = 5;
    std::array<uint8_t, bytePitch*h> bytes;
    std::array<uint16_t, halfPitch*h> rgba;
    std::array<uint16_t, scenePitch*sceneH> scene;
    bytes.fill(127); rgba.fill(0x3800); scene.fill(0x3800); // Row padding must never count.
    std::array<uint32_t, 3*256> expectedBytes{}, expectedGallery{}, byteResult{};
    std::array<uint32_t, 3*17> expectedUnorm{}, expectedGalleryUnorm{}, unormResult{};
    std::array<uint32_t, 3*257> expectedHalf{}, halfResult{};
    std::array<uint32_t, 3*256> expectedPreview{};
    expectedPreview[0] = expectedPreview[256 + 128] = expectedPreview[512 + 255] = w*h;
    std::array<uint32_t, 512> expectedGain{}, gainResult{};
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        auto* b = &bytes[y*bytePitch + x*4];
        b[0] = 17*x; b[1] = 23*y; b[2] = 200; b[3] = 91;
        auto* f = &rgba[y*halfPitch + x*4];
        f[0] = 0xb800; f[1] = 0x3800; f[2] = 0x4000; // -0.5, 0.5, 2
        ++expectedHalf[0]; ++expectedHalf[257 + 66]; ++expectedHalf[514 + 256];
        for (int c = 0; c < 3; ++c) {
            ++expectedGain[b[c]];
            ++expectedBytes[256*c + b[c]];
            ++expectedUnorm[17*c + b[c]*16/255];
            if (x % 3 == 0 && y % 3 == 0) {
                ++expectedGallery[256*c + b[c]];
                ++expectedGalleryUnorm[17*c + b[c]*16/255];
            }
        }
    }
    for (int y = 0; y < sceneH; ++y) for (int x = 0; x < sceneW; ++x) {
        scene[y*scenePitch + x] = x == y ? 0x3c00 : 0x3a00; // 1 or 0.75
        ++expectedGain[256 + (x == y ? 255 : 191)];
    }
    if (rgba8Dense(bytes.data(), w, h, bytePitch, 256, byteResult.data()) || byteResult != expectedBytes ||
        rgba8Dense(bytes.data(), w, h, bytePitch, 17, unormResult.data()) || unormResult != expectedUnorm ||
        rgba8(bytes.data(), w, h, bytePitch, 256, byteResult.data()) || byteResult != expectedGallery ||
        rgba8(bytes.data(), w, h, bytePitch, 17, unormResult.data()) || unormResult != expectedGalleryUnorm ||
        rgba16f(rgba.data(), w, h, 2*halfPitch, 257, {1, .5f, 1}, 2.25f, halfResult.data()) || halfResult != expectedHalf ||
        preview16f(rgba.data(), w, h, 2*halfPitch, byteResult.data()) || byteResult != expectedPreview ||
        gainmap(bytes.data(), bytePitch, scene.data(), 2*scenePitch, w, h, sceneW, sceneH, gainResult.data()) ||
        gainResult != expectedGain) {
        std::cerr << "Histogram data API produced incorrect counts\n";
        return 1;
    }
    if (!rgba8(bytes.data(), w, h, w*4 - 1, 256, byteResult.data()) ||
        !rgba8Dense(bytes.data(), w, h, w*4 - 1, 256, byteResult.data()) ||
        !preview16f(rgba.data(), w, h, 2*halfPitch - 1, byteResult.data()) ||
        !rgba16f(rgba.data(), w, h, 2*halfPitch - 1, 257, {1, 1, 1}, 0, halfResult.data()) ||
        !gainmap(bytes.data(), w*4 - 1, scene.data(), 2*scenePitch, w, h, sceneW, sceneH, gainResult.data()) ||
        !gainmap(bytes.data(), bytePitch, scene.data(), 2*sceneW - 2, w, h, sceneW, sceneH, gainResult.data())) {
        std::cerr << "Histogram data API accepted an invalid pitch\n";
        return 1;
    }
}
