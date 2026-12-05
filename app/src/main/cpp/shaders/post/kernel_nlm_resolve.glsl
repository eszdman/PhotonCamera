#define BROAD_PASS 0
precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Fine;
uniform sampler2D Mid;
uniform int ColorScale;
#if BROAD_PASS
uniform sampler2D Wide;
#endif
out vec4 Output;

vec2 blockUV(ivec2 p, ivec2 size, ivec2 grid, int stepSize) {
    ivec2 last = grid - 1;
    vec2 t = (vec2(p) + 0.5) / float(stepSize) - 0.5;
    ivec2 base = clamp(ivec2(floor(t)), ivec2(0), last);
    ivec2 next = min(base + 1, last);
    vec2 lo = 0.5 * vec2(base * stepSize + min((base + 1) * stepSize, size));
    vec2 hi = 0.5 * vec2(next * stepSize + min((next + 1) * stepSize, size));
    vec2 frac = clamp((vec2(p) + 0.5 - lo) / max(hi - lo, vec2(1.0)), 0.0, 1.0);
    return (vec2(base) + frac + 0.5) / vec2(last + 1);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 size = textureSize(Fine, 0);
    vec3 mid = texture(Mid, blockUV(p, size, textureSize(Mid, 0), ColorScale)).rgb;
    // Keep the full chroma correction and 35% of the intermediate
    // luma correction. The widest level separately addresses luma blotches.
    vec3 result = texelFetch(Fine, p, 0).rgb + mid - 0.65 * dot(mid, vec3(1./3.));
#if BROAD_PASS
    result += texture(Wide, blockUV(p, size, textureSize(Wide, 0), 4*ColorScale)).rgb;
#endif
    Output = vec4(result, 1.);
}
