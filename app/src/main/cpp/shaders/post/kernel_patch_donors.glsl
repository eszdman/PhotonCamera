// Gather eight directions at each radius, in two groups of four.
const ivec2 directions[8] = ivec2[8](ivec2(-1, -1), ivec2(0, -1), ivec2(1, -1), ivec2(-1, 0), ivec2(1, 0),
                                     ivec2(-1, 1), ivec2(0, 1), ivec2(1, 1));
const int radii[4] = int[4](2, 4, 7, 10);
