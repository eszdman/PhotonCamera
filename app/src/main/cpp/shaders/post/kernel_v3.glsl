#define COARSE_PASS 0
precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D InputBuffer;
uniform sampler2D KernelsMap;
uniform vec2 MapOrigin;
uniform vec2 MapExtent;
uniform float KernelWidthScale;
#if COARSE_PASS
uniform ivec2 FullSize;
uniform int ColorScale;
#endif
layout(rgba16f, binding = 0) writeonly uniform image2D Output;

vec3 precisionAt(ivec2 p, ivec2 last) {
    vec3 k = texelFetch(KernelsMap, clamp(p, ivec2(0), last), 0).rgb;
    vec2 s = max(k.xy, vec2(1e-4));
    float rho = clamp(k.z, -0.9999, 0.9999);
    return vec3(1.0 / (s.x*s.x), -rho / (s.x*s.y), 1.0 / (s.y*s.y))
         / (1.0 - rho*rho);
}

vec3 interpolatedPrecision(vec2 pixelCenter) {
    ivec2 grid = textureSize(KernelsMap, 0);
    vec2 pos = (pixelCenter + MapOrigin) * (vec2(grid) / MapExtent) - 0.5;
    ivec2 base = ivec2(floor(pos));
    vec2 f = fract(pos);
    ivec2 last = grid - 1;
    return mix(mix(precisionAt(base, last), precisionAt(base + ivec2(1,0), last), f.x),
               mix(precisionAt(base + ivec2(0,1), last), precisionAt(base + 1, last), f.x), f.y);
}

ivec2 reflectPixel(ivec2 p, ivec2 last) {
    // Mirror arbitrarily small coarse levels, including singleton axes.
    ivec2 period = 2 * last;
    ivec2 r = abs(p) % max(period, ivec2(1));
    return min(r, period - r);
}

// Symmetric pairs share an exact Gaussian weight. Accumulating differences
// also preserves constant images exactly after the binary16 store.
const int radius = 5;
const int tileWidth = int(gl_WorkGroupSize.x) + 2 * radius;
const int tileHeight = int(gl_WorkGroupSize.y) + 2 * radius;
shared vec4 samples[tileWidth * tileHeight];

void main() {
    ivec2 last = textureSize(InputBuffer, 0) - 1;
    ivec2 origin = ivec2(gl_WorkGroupID.xy * gl_WorkGroupSize.xy) - radius;
    bool interior = all(greaterThanEqual(origin, ivec2(0))) &&
                    all(lessThanEqual(origin + ivec2(tileWidth, tileHeight) - 1, last));
    for (int i = int(gl_LocalInvocationIndex); i < tileWidth * tileHeight;
         i += int(gl_WorkGroupSize.x * gl_WorkGroupSize.y)) {
        ivec2 pos = origin + ivec2(i % tileWidth, i / tileWidth);
        samples[i] = texelFetch(InputBuffer, interior ? pos : reflectPixel(pos, last), 0);
    }
    barrier();
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThan(p, last))) return;
#if COARSE_PASS
    ivec2 start = p * ColorScale;
    vec2 pixelCenter = 0.5 * vec2(start + min(start + ColorScale, FullSize));
#else
    vec2 pixelCenter = vec2(p) + 0.5;
#endif
    vec3 precisionEntries = interpolatedPrecision(pixelCenter) / max(KernelWidthScale * KernelWidthScale, 1e-10);
    int at = (int(gl_LocalInvocationID.y) + radius) * tileWidth + int(gl_LocalInvocationID.x) + radius;
    vec3 center = samples[at].rgb;
    vec3 sum = vec3(0);
    float mass = 1.0;
    // A tap outside 5.3 marginal standard deviations has weight below 8e-7.
    // Marginal bounds include tilted ellipses. The 11x11 window is the cap.
    float det = precisionEntries.x * precisionEntries.z - precisionEntries.y * precisionEntries.y;
    vec2 variance = precisionEntries.zx / max(det, 1e-20);
    ivec2 reach = ivec2(min(vec2(radius), 5.3 * sqrt(variance)));
    for (int y = 0; y <= reach.x; ++y) {
        for (int x = y == 0 ? 1 : -reach.y; x <= reach.y; ++x) {
            float q = dot(precisionEntries, vec3(y*y, 2*y*x, x*x));
            float weight = exp(-0.5 * max(q, 0.0));
            int offset = y * tileWidth + x;
            sum += weight * ((samples[at + offset].rgb - center) + (samples[at - offset].rgb - center));
            mass += 2.0 * weight;
        }
    }
    vec3 delta = sum / mass;
#if COARSE_PASS
    imageStore(Output, p, vec4(delta - dot(delta, vec3(1.0 / 3.0)), 0.0));
#else
    imageStore(Output, p, vec4(center + delta, 1.0));
#endif
}
