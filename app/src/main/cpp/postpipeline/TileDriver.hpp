#pragma once

#include "PostPipeline.hpp"
#include <algorithm>
#include <vector>

namespace photon::post {

/** Horizontal output bands [begin, end) for an image of height h. */
inline std::vector<std::pair<int, int>> computeBands(int height, int rows) {
    if (height < 0 || rows <= 0) throw std::invalid_argument("Invalid band geometry");
    std::vector<std::pair<int, int>> bands;
    for (int y = 0; y < height; y += rows)
        bands.emplace_back(y, std::min(y + rows, height));
    return bands;
}

/** Expand [begin, end) by halo and clamp to the image. */
inline std::pair<int, int> expandWindow(int begin, int end, int size, int halo) {
    return {std::max(0, begin - halo), std::min(size, end + halo)};
}

/** Provable interior rows after a stencil stage with the given halo. */
inline std::pair<int, int> clampInterior(int begin, int rows, int height, int halo) {
    return {begin, std::max(begin, std::min(begin + rows, height - halo))};
}

/**
 * Tail band height. The old GL implementation used 512 rows because wide
 * bands amortise the halo and divide common capture heights cleanly.
 */
inline constexpr int tailTileRows = 512;

/** Combined halo of CaptureSharpening (5), CorrectingFlow (4) and Sharpen2 (2). */
inline constexpr int tailHalo = 8;

} // namespace photon::post
