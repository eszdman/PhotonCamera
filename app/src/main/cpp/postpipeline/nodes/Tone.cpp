//
// Created by eszdman on 21.11.2026.
//

#include "PostNodes.hpp"
#include <algorithm>

namespace photon::post {
ToneNode::Matrix ToneNode::shaderMatrix(const std::array<float, 9>& values) {
    Matrix matrix{};
    for (int col = 0; col < 3; ++col)
        for (int row = 0; row < 3; ++row) matrix[col][row] = values[3 * row + col];
    return matrix;
}
Plane<Format::rgba32f> ToneNode::uploadHsv(PostState& s) const {
    const auto size = tone.hsvSize;
    if (size.x < 1 || size.y < 1 || tone.hsvMap.size() != uint64_t(size.x) * size.y * 3)
        throw std::invalid_argument("Invalid DCP hue/saturation map");
    const auto pixels = tone.hsvMap.size() / 3;
    std::vector<float> texels(pixels * 4, 1.f);
    for (size_t i = 0; i < pixels; ++i)
        std::copy_n(tone.hsvMap.data() + i * 3, 3, texels.data() + i * 4);
    return s.uploadRgba32f(texels, size);
}
} // namespace photon::post
