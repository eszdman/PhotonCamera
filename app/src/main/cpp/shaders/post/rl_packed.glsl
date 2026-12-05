#define UPDATE 0
uniform sampler2D SourceBuffer;
uniform sampler2D ReferenceBuffer;
uniform ivec2 validSize;
uniform float CENTER_WEIGHT;
uniform float PAIR_WEIGHT;
uniform float PAIR_OFFSET;
uniform float CORNER_WEIGHT;
layout(rgba16f, binding = 0) writeonly uniform image2D OutputBuffer;

// Each lane handles four adjacent luminance samples. Share the horizontal
// convolution (including its original FP16 rounding) with the vertical pass.
const int width = int(gl_WorkGroupSize.x);
const int height = int(gl_WorkGroupSize.y);
shared vec4 horizontal[(height + 4) * width];
shared vec4 outerPairs[(height + 4) * width];

vec4 padLast(vec4 v) {
    int last = (validSize.x - 1) % 4;
    for (int c = last + 1; c < 4; ++c) v[c] = v[last];
    return v;
}

void main() {
    ivec2 origin = ivec2(gl_WorkGroupID.xy * gl_WorkGroupSize.xy);
    int lastX = (validSize.x - 1) / 4;
    float outer = PAIR_WEIGHT * (PAIR_OFFSET - 1.0);
    float inner = PAIR_WEIGHT - outer;
    for (int i = int(gl_LocalInvocationIndex); i < width * (height + 4); i += width * height) {
        ivec2 q = origin + ivec2(i % width, i / width - 2);
        q = clamp(q, ivec2(0), ivec2(lastX, validSize.y - 1));
        vec4 center = texelFetch(SourceBuffer, q, 0);
        vec4 left = q.x == 0 ? vec4(center.x) : texelFetch(SourceBuffer, q - ivec2(1, 0), 0);
        vec4 right = q.x == lastX ? vec4(center[(validSize.x - 1) % 4]) : texelFetch(SourceBuffer, q + ivec2(1, 0), 0);
        vec4 pair = vec4(left.zw, center.xy) + vec4(center.zw, right.xy);
        vec4 h = CENTER_WEIGHT * center;
        h += inner * (vec4(left.w, center.xyz) + vec4(center.yzw, right.x));
        h += outer * pair;
        if (q.x == lastX) h = padLast(h);
        horizontal[i] = vec4(unpackHalf2x16(packHalf2x16(h.xy)), unpackHalf2x16(packHalf2x16(h.zw)));
        outerPairs[i] = pair;
    }
    barrier();
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x > lastX || p.y >= validSize.y) return;
    int at = int(gl_LocalInvocationIndex) + 2 * width;
    vec4 blurred = CENTER_WEIGHT * horizontal[at];
    blurred += inner * (horizontal[at - width] + horizontal[at + width]);
    blurred += outer * (horizontal[at - 2 * width] + horizontal[at + 2 * width]);
    blurred -= CORNER_WEIGHT * (outerPairs[at - 2 * width] + outerPairs[at + 2 * width]);
    blurred = max(blurred / (1.0 - 4.0 * CORNER_WEIGHT), vec4(0.0));
    vec4 reference = texelFetch(ReferenceBuffer, p, 0);
#if UPDATE
    vec4 value = reference * blurred;
#else
    vec4 value = reference / max(blurred, vec4(1e-7));
#endif
    imageStore(OutputBuffer, p, p.x == lastX ? padLast(value) : value);
}
