// Portable public-API test: no graphics context, Android SDK, or Vulkan loader.
#include "photon_histogram.hpp"
#include <array>
#include <iostream>

int main() {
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
        gainmap(bytes.data(), bytePitch, scene.data(), 2*scenePitch, w, h, sceneW, sceneH, gainResult.data()) ||
        gainResult != expectedGain) {
        std::cerr << "Histogram data API produced incorrect counts\n";
        return 1;
    }
    if (!rgba8(bytes.data(), w, h, w*4 - 1, 256, byteResult.data()) ||
        !rgba8Dense(bytes.data(), w, h, w*4 - 1, 256, byteResult.data()) ||
        !rgba16f(rgba.data(), w, h, 2*halfPitch - 1, 257, {1, 1, 1}, 0, halfResult.data()) ||
        !gainmap(bytes.data(), w*4 - 1, scene.data(), 2*scenePitch, w, h, sceneW, sceneH, gainResult.data()) ||
        !gainmap(bytes.data(), bytePitch, scene.data(), 2*sceneW - 2, w, h, sceneW, sceneH, gainResult.data())) {
        std::cerr << "Histogram data API accepted an invalid pitch\n";
        return 1;
    }
}
