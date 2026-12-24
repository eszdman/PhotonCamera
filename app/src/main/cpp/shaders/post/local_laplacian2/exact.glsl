#define FINAL_OUTPUT 0

uniform sampler2D FineBuffer;
uniform sampler2D CoarseBuffer;
uniform sampler2D ReconstructedBuffer;
uniform bool deltaIn;
uniform int radius;
uniform float sigma;
uniform float highlights;
uniform float shadows;
uniform float detail;

#if FINAL_OUTPUT == 1
uniform sampler2D Source;
#include "color.glsl"
out vec4 Output;
#endif

// Only the first fine level receives an absolute reconstruction. Subsequent
// levels carry D = reconstruction - Gaussian in four FP16 lanes.
float expandDelta(ivec2 p) {
    ivec2 phase = p & 1;
    float sum = 0.0;
    for (int y = phase.y - 1; y <= 1; ++y) {
        float wy = phase.y == 1 ? 4.0 : (y == 0 ? 6.0 : 1.0);
        for (int x = phase.x - 1; x <= 1; ++x) {
            float wx = phase.x == 1 ? 4.0 : (x == 0 ? 6.0 : 1.0);
            ivec2 q = p / 2 + ivec2(x, y);
            float d = texelFetch(ReconstructedBuffer, q, 0).r;
            if (!deltaIn) d -= texelFetch(CoarseBuffer, q, 0).r;
            sum += wx * wy * d;
        }
    }
    return sum / 64.0;
}

// Deviation from identity r(x; g) - x, c = x - g. Inside 2 sigma the
// quadratic Bezier simplifies to c * abs(c) * (slope - 1) / (4 sigma).
float deviation(float c) {
    float d = abs(c);
    float slope = c > 0.0 ? shadows : highlights;
    float bend = d <= 2.0 * sigma ? c * d / (4.0 * sigma) : c - sign(c) * sigma;
    return (slope - 1.0) * bend + detail * c * exp(-1.5 * c * c / (sigma * sigma));
}

// Separable expand(reduce) weights for even and odd coordinates. Normalize
// after truncation. The Vulkan fetch helper clamps at the full image edge.
const vec2 kernel[5] = vec2[5](vec2(38, 8), vec2(28, 7), vec2(12, 4), vec2(4, 1), vec2(1, 0));
float localDeviation(ivec2 p, float g) {
    ivec2 phase = p & 1;
    vec2 mass = kernel[0];
    for (int i = 1; i <= radius; ++i) mass += 2.0 * kernel[i];
    float sum = 0.0;
    for (int y = -radius; y <= radius; ++y) {
        float row = 0.0;
        for (int x = -radius; x <= radius; ++x) {
            float sampleLuma = texelFetch(FineBuffer, p + ivec2(x, y), 0).r;
            row += kernel[abs(x)][phase.x] * deviation(sampleLuma - g);
        }
        sum += kernel[abs(y)][phase.y] * row;
    }
    return sum / (mass[phase.x] * mass[phase.y]);
}

float lumaAt(ivec2 p) {
    float g = texelFetch(FineBuffer, p, 0).r;
    return expandDelta(p) - localDeviation(p, g);
}

#if FINAL_OUTPUT == 1
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    float delta = lumaAt(p);
    vec4 source = texelFetch(Source, p, 0);
    float luma = dot(source.rgb, vec3(0.2126, 0.7152, 0.0722));
    Output = transferColor(source, luma, luma + delta);
}
#else
#include "packed_output.glsl"
#endif
