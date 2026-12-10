#pragma once
#include <tinydng.h>
#include <algorithm>
#include <cmath>
#include <vector>

// Shared Camera2 channel-to-CFA mapping and DNG OpcodeList2 geometry.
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
    // Camera2 channel order is fixed (R, G, G, B); each channel's position
    // in the Bayer cell depends on the CFA pattern.
    static const int phaseRow[4][4] = {
            {0, 0, 1, 1}, // RGGB: R(0,0) G(0,1) G(1,0) B(1,1)
            {0, 0, 1, 1}, // GRBG: R(0,1) G(0,0) G(1,1) B(1,0)
            {1, 0, 1, 0}, // GBRG: R(1,0) G(0,0) G(1,1) B(0,1)
            {1, 0, 1, 0}, // BGGR: R(1,1) G(0,1) G(1,0) B(0,0)
    };
    static const int phaseCol[4][4] = {
            {0, 1, 0, 1}, // RGGB
            {1, 0, 1, 0}, // GRBG
            {0, 0, 1, 1}, // GBRG
            {1, 1, 0, 0}, // BGGR
    };
    const int pattern = (cfa >= 0 && cfa <= 3) ? cfa : 0;
    for (int c = 0; c < 4; c++) {
        gainMaps[c].top = static_cast<unsigned int>(ymin + phaseRow[pattern][c]);
        gainMaps[c].left = static_cast<unsigned int>(xmin + phaseCol[pattern][c]);
    }
}
