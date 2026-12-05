#define COARSE_COLOR 0
precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D InputBuffer;
uniform sampler2D Gaussian;
uniform vec2 NoiseModel;
uniform float WienerStrength;
#if COARSE_COLOR
uniform sampler2D CoarseColor;
uniform int ColorScale;
#if COARSE_COLOR == 2
uniform sampler2D WideCorrection;
uniform int WideScale;
#endif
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
#endif
out vec4 Output;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 size = textureSize(Gaussian, 0);
    vec3 base = texelFetch(Gaussian, p, 0).rgb;
    const vec3 luma = vec3(1.0 / 3.0);
    float mean = dot(base, luma);
    // Estimate signal power on the filtered pilot, in linear-light units.
    // Center the moments to avoid cancellation in nearly uniform highlights.
    float sum = 0.0, squares = 0.0;
    ivec2 last = size - 1;
    for (int y = -1; y <= 1; ++y) {
        for (int x = -1; x <= 1; ++x) {
            ivec2 pos = last - abs(last - abs(p + ivec2(x, y)));
            float d = dot(texelFetch(Gaussian, max(pos, ivec2(0)), 0).rgb - base, luma);
            sum += d;
            squares += d * d;
        }
    }
    float signalPower = max(squares / 9.0 - (sum / 9.0) * (sum / 9.0), 0.0);
    float noisePower = NoiseModel.x * max(mean, 0.0) + NoiseModel.y;
    float gain = signalPower / max(signalPower + noisePower, 1e-12);
    float residual = dot(texelFetch(InputBuffer, p, 0).rgb - base, luma);
    vec3 result = base + WienerStrength * gain * residual;
#if COARSE_COLOR
    result += texture(CoarseColor, blockUV(p, size, textureSize(CoarseColor, 0), ColorScale)).rgb;
#if COARSE_COLOR == 2
    result += texture(WideCorrection, blockUV(p, size, textureSize(WideCorrection, 0), WideScale)).rgb;
#endif
#endif
    Output = vec4(result, 1.0);
}
