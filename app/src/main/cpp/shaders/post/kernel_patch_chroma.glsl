precision highp float;
precision highp int;
precision highp sampler2D;
// Re-estimate chroma along an edge from the impulse-robust pre-pyramid RGB.
// Opposed samples must support the same color and a resolved cross-edge change.
uniform sampler2D Result;
uniform sampler2D Guide;
uniform sampler2D Source;

uniform vec2 Noise;
uniform vec3 Gains;
uniform ivec2 Shift;
uniform ivec2 SupportSize;
layout(std430, binding = 0) buffer Counts { float countValues[]; };
float sampleCount(ivec2 p) {
    ivec2 q = clamp((p + Shift) / 2, ivec2(0), SupportSize - 1);
    return max(countValues[q.y * SupportSize.x + q.x], 1.);
}

layout(rgba16f, binding = 0) writeonly uniform image2D Output;
const vec3 luma = vec3(.2126, .7152, .0722);
vec2 chroma(vec3 v) { return v.rb - v.gg; }
float distance2(vec2 d, vec2 iv) { return dot(d * d, iv); }
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(p, textureSize(Result, 0)))) return;
    vec3 base = texelFetch(Result, p, 0).rgb, center = texelFetch(Guide, p, 0).rgb;
    vec2 c = chroma(center);
    float n = sampleCount(p);
    vec3 variance = (Noise.x * max(center, base) * Gains + Noise.y * Gains * Gains) / n;
    vec2 iv = 1. / max(variance.rb + variance.gg, vec2(1e-10));
    const ivec2 axes[4] = ivec2[4](ivec2(1, 0), ivec2(0, 1), ivec2(1, 1), ivec2(1, -1));
    vec2 target = vec2(0.);
    float mass = 0., confidence = 0.;
    for (int i = 0; i < 4; ++i) {
        ivec2 d = axes[i], normal = ivec2(-d.y, d.x);
        vec2 a = .5 * (chroma(texelFetch(Guide, p + d, 0).rgb) + chroma(texelFetch(Guide, p + 2 * d, 0).rgb));
        vec2 b = .5 * (chroma(texelFetch(Guide, p - d, 0).rgb) + chroma(texelFetch(Guide, p - 2 * d, 0).rgb));
        vec2 average = .5 * (a + b);
        // Test both sides separately so a narrow stripe can be supported even
        // when both exterior samples have the same hue.
        vec2 e = chroma(texelFetch(Guide, p + 5 * normal, 0).rgb) - average;
        vec2 f = chroma(texelFetch(Guide, p - 5 * normal, 0).rgb) - average;
        float contrast = max(distance2(e, iv), distance2(f, iv));
        float disagreement = distance2(a - b, iv) + distance2(c - average, iv);
        float weight = 1. / (1. + disagreement * disagreement * .10);
        float snr = max(contrast - 6., 0.);
        float evidence = snr * snr / (snr * snr + 100.);
        // Estimate hue from the original along-edge samples, with the robust
        // guide as a bounded reference for each arm.
        vec2 s1 = .5 * (chroma(texelFetch(Source, p + d, 0).rgb) + chroma(texelFetch(Source, p + 2 * d, 0).rgb));
        vec2 s2 = .5 * (chroma(texelFetch(Source, p - d, 0).rgb) + chroma(texelFetch(Source, p - 2 * d, 0).rgb));
        vec2 limit = 2. * inversesqrt(iv);
        vec2 observed = average + .5 * (clamp(s1 - a, -limit, limit) + clamp(s2 - b, -limit, limit));
        float vote = weight * (.005 + evidence);
        target += vote * (.12 * c + .88 * observed);
        mass += vote;
        vec2 residualA = a + clamp(s1 - a, -limit, limit) - chroma(base);
        vec2 residualB = b + clamp(s2 - b, -limit, limit) - chroma(base);
        float commonPower = max(dot(residualA * residualB, iv) - 3., 0.);
        float corroboration = commonPower / (commonPower + 6.);
        confidence = max(confidence, evidence * (weight * (1. + .75 * (1. - weight) * corroboration)));
    }
    vec2 change = confidence * (target / max(mass, 1e-12) - chroma(base));
    // Invert (R-G,B-G) with a zero luminance correction. Respect RGB gamut
    // by scaling the whole vector so its direction and luminance are preserved.
    vec3 delta = vec3(change.x, 0., change.y) - dot(change, luma.rb);
    vec3 capacity = base / max(-delta, vec3(1e-12));
    float stepSize = 1.;
    for (int i = 0; i < 3; ++i)
        if (delta[i] < 0.) stepSize = min(stepSize, capacity[i]);
    imageStore(Output, p, vec4(max(base + stepSize * delta, 0.), texelFetch(Result, p, 0).a));
}
