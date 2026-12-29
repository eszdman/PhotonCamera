#pragma once

#include <array>
#include <vector>

namespace photon {
// Effective independent-frame count at each packed Bayer quad of an equal-exposure burst.
// Not exported after motion cleanup: post uses the merged variance directly.
struct DenoiseSupport {
    int width = 0, height = 0, frames = 0;
    std::array<float, 2> singleFrameNoise{};
    std::vector<float> effective;
};
}
