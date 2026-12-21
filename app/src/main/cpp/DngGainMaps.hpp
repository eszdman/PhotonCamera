#pragma once
#include <tinydng.h>
#include <algorithm>
#include <cmath>
#include <vector>

// Position (2*row + column) of each Camera2 channel [R, G-even, G-odd, B]
// in an RGGB, GRBG, GBRG or BGGR Bayer cell, shared by DNG export and replay.
inline constexpr unsigned dngGainPhase[4][4] = {
    {0, 1, 2, 3}, {1, 0, 3, 2}, {2, 0, 3, 1}, {3, 1, 2, 0}
};
inline void buildDngGainMaps(tinydng_gainmap* gainMaps, std::vector<float>* gains,
        int cfa, const float* gainMap, int xmin, int ymin, int xmax, int ymax, int width, int height) {
    // Camera2 lens shading map: row-major grid of [R, G, G, B] gain factors.
    // One DNG GainMap opcode per CFA channel. RowPitch/ColPitch = 2 (set by
    // the GainMap constructor) makes each map address only its channel's
    // pixels, so all maps share the same Area bounds (top/left/bottom/right
    // from the active array rect) and differ only in the Area's top/left
    // corner, offset to that channel's position in the 2x2 Bayer cell.
    for (int c = 0; c < 4; ++c) {
        auto &g = gainMaps[c];
        auto &plane = gains[c];
        plane.resize(size_t(width) * height);
        for (size_t i = 0; i < plane.size(); ++i) {
            float value = gainMap[4 * i + c];
            plane[i] = std::isfinite(value) ? value : 1.0f;
        }
        g.opcode_list = 2;
        g.planes = g.map_planes = 1;
        g.row_pitch = g.col_pitch = 2;
        g.right = xmax;
        g.bottom = ymax;
        g.map_points_h = width;
        g.map_points_v = height;
        g.map_spacing_h = 1.0 / std::max(width - 1, 1);
        g.map_spacing_v = 1.0 / std::max(height - 1, 1);
        g.pixels = plane.data();
        g.pixel_count = plane.size();
    }
    const auto& phase = dngGainPhase[(cfa >= 0 && cfa <= 3) ? cfa : 0];
    for (int c = 0; c < 4; c++) {
        gainMaps[c].top = ymin + phase[c] / 2;
        gainMaps[c].left = xmin + phase[c] % 2;
    }
}
