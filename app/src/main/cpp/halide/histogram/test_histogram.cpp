// Portable public-API test: no graphics context, Android SDK, or Vulkan loader.
#include "photon_histogram.hpp"
#include <array>
#include <iostream>

int main() {
    using namespace photon::histogram;
    constexpr int w = 5, h = 4, bytePitch = 24, halfPitch = 24, scenePitch = 7;
    std::array<uint8_t, bytePitch*h> bytes;
    std::array<uint16_t, halfPitch*h> rgba;
    std::array<uint16_t, scenePitch*h> scene;
    bytes.fill(127); rgba.fill(0x3800); scene.fill(0x3800); // Row padding must never count.
    std::array<uint32_t, 3*256> expectedBytes{}, byteResult{};
    std::array<uint32_t, 3*257> expectedHalf{}, halfResult{};
    std::array<uint32_t, 512> expectedGain{}, gainResult{};
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) {
        auto* b = &bytes[y*bytePitch + x*4];
        b[0] = x; b[1] = y; b[2] = 200; b[3] = 91;
        auto* f = &rgba[y*halfPitch + x*4];
        f[0] = 0xb800; f[1] = 0x3800; f[2] = 0x4000; // -0.5, 0.5, 2
        scene[y*scenePitch + x] = 0x3a00; // 0.75
        for (int c = 0; c < 3; ++c) ++expectedGain[b[c]];
        if (x % 3 || y % 3) continue;
        for (int c = 0; c < 3; ++c) ++expectedBytes[256*c + b[c]];
        ++expectedHalf[0]; ++expectedHalf[257 + 66]; ++expectedHalf[514 + 256];
        ++expectedGain[256 + 191];
    }
    if (rgba8(bytes.data(), w, h, bytePitch, 256, byteResult.data()) || byteResult != expectedBytes ||
        rgba16f(rgba.data(), w, h, 2*halfPitch, 257, {1, .5f, 1}, 2.25f, halfResult.data()) || halfResult != expectedHalf ||
        gainmap(bytes.data(), bytePitch, scene.data(), 2*scenePitch, w, h, gainResult.data()) || gainResult != expectedGain ||
        rgba8(bytes.data(), w, h, w*4 - 1, 256, byteResult.data()) == 0) {
        std::cerr << "Histogram data API failed\n";
        return 1;
    }
}
