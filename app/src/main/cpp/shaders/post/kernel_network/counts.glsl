uniform ivec2 Phase;
uniform sampler2D Counts;
float sampleCount(ivec2 p) {
    ivec2 q = clamp((p + Phase) / 2, ivec2(0), textureSize(Counts, 0) - 1);
    return max(texelFetch(Counts, q, 0).r, 1.);
}
