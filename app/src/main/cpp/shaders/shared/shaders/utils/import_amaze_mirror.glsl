// Reproduces amaze_glsl/pad.py exactly: the top border rows are sliced from
// the image (border row j <- image row 32 - j, period-32 mirror) while the
// side columns are sliced from the already row-padded buffer (left border
// col j <- image col 16 - j, right border col j <- image col W - 2 - j;
// bottom row j <- image row H - 2 - j).  All rules preserve the Bayer phase.
//
// Tiled processing: u_off places the window anywhere in the full image.
// Window texels are addressed in whole-image padded coordinates and clamped
// to that domain before mirroring, so a tile reaching past the image edge
// sees exactly the values the whole-image pad plus the staging edge clamp
// would have produced.
int srcRow(int r, int n) {
    if (r < 16) return 32 - r;
    if (r < n + 16) return r - 16;
    return 2 * n + 14 - r;
}

int srcCol(int c, int n) {
    if (c < 16) return 16 - c;
    if (c < n + 16) return c - 16;
    return 2 * n + 14 - c;
}

ivec2 mirroredCfa(ivec2 p, ivec2 offset, ivec2 size) {
    ivec2 fp = clamp(p + offset + ivec2(16), ivec2(0), size + ivec2(31));
    ivec2 s = ivec2(srcCol(fp.x, size.x), srcRow(fp.y, size.y));
    return clamp(s, ivec2(0), size - 1);
}
