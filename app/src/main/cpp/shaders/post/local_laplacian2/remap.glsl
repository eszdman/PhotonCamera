uniform sampler2D RemapLut;
uniform float lutTexel; // 1 / LUT width

float remap(float g, float anchor) {
    // The curve includes both endpoints. Map [0, 1] to the first and last texel centers.
    float u = g + (0.5 - g) * lutTexel;
    return texture(RemapLut, vec2(u, anchor)).r;
}
