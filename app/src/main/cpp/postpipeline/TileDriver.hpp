#pragma once

#include "PostPipeline.hpp"
#include <algorithm>
#include <utility>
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
 * Input-space range covered by one display-oriented band. Mirroring happens in
 * display space before the inverse rotation, exactly as in extract_band.
 */
inline std::pair<int, int> inputBandForDisplay(int outBegin, int outEnd, int outHeight,
                                               int inWidth, int inHeight, int rotation, bool mirror) {
    if (outEnd <= outBegin || outHeight <= 0)
        throw std::invalid_argument("Invalid display band");
    switch (rotation) {
    case 90:  return {outBegin, outEnd};
    case 270: return {inWidth - outEnd, inWidth - outBegin};
    case 180:
        return mirror ? std::pair<int, int>{outBegin, outEnd}
                      : std::pair<int, int>{inHeight - outEnd, inHeight - outBegin};
    default:
        return mirror ? std::pair<int, int>{inHeight - outEnd, inHeight - outBegin}
                      : std::pair<int, int>{outBegin, outEnd};
    }
}

/** Tail band height. The old GL implementation used 512 rows because wide
 * bands amortise the halo and divide common capture heights cleanly. */
inline constexpr int tailTileRows = 512;

/** Combined halo of CaptureSharpening (5) and Sharpen2 (2), rounded up.
 * CorrectingFlow is not part of the banded tail and keeps the full path. */
inline constexpr int tailHalo = 8;

} // namespace photon::post
