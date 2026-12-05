uniform ivec2 Phase;
uniform ivec2 SupportSize;
layout(std430, binding = 0) buffer Counts { float values[]; };
float sampleCount(ivec2 p) {
    ivec2 q = clamp((p + Phase) / 2, ivec2(0), SupportSize - 1);
    return max(values[q.y * SupportSize.x + q.x], 1.);
}
