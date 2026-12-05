precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D InputBuffer;
uniform sampler2D KernelsMap;
uniform vec2 MapOrigin;
uniform vec2 MapExtent;
uniform vec2 NoiseModel;
uniform float KernelWidthScale;
uniform float WienerStrength;
layout(rgba16f, binding = 0) writeonly uniform image2D Output;
#include "kernel_nlm_map.glsl"

// Compare the near 3x3 and four more centers at distance two. Each patch
// has an RGB center and four neighboring luminance samples.
const int halo = 3;
const int pitch = int(gl_WorkGroupSize.x) + 2 * halo;
const int rows = int(gl_WorkGroupSize.y) + 2 * halo;
shared vec4 samples[pitch * rows];
vec4 lumaPatch(int at) {
    return vec4(samples[at-1].a, samples[at+1].a, samples[at-pitch].a, samples[at+pitch].a);
}

void main() {
    ivec2 start = ivec2(gl_WorkGroupID.xy * gl_WorkGroupSize.xy) - halo;
    ivec2 last = textureSize(InputBuffer, 0) - 1;
    for (int i = int(gl_LocalInvocationIndex); i < pitch * rows; i += int(gl_WorkGroupSize.x * gl_WorkGroupSize.y)) {
        ivec2 pos = clamp(start + ivec2(i % pitch, i / pitch), ivec2(0), last);
        vec3 rgb = texelFetch(InputBuffer, pos, 0).rgb;
        samples[i] = vec4(rgb, dot(rgb, vec3(1./3.)));
    }
    barrier();
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThan(p, last))) return;
    int at = (int(gl_LocalInvocationID.y) + halo) * pitch + int(gl_LocalInvocationID.x) + halo;
    vec3 center = samples[at].rgb;
    vec4 reference = lumaPatch(at);
    vec3 q = kernelPrecision(vec2(p) + 0.5);
    float area = inversesqrt(max(q.x*q.z - q.y*q.y, 1e-12));
    float radius = clamp(1. + sqrt(area) * KernelWidthScale, 1.1, 3.);
    q *= area / (radius * radius);
    float variance = max(NoiseModel.x * max(dot(center, vec3(1./3.)), 0.) + NoiseModel.y, 1e-12);
    vec3 sum = vec3(0.);
    float second = 0., mass = 1.;
    for (int y = -2; y <= 2; ++y) {
        for (int x = -2; x <= 2; ++x) {
            if ((x == 0 && y == 0) || abs(x) + abs(y) > 2) continue;
            int other = at + y*pitch + x;
            vec3 delta = samples[other].rgb - center;
            vec4 d = lumaPatch(other) - reference;
            float energy = 2. * dot(delta, delta) + 3. * dot(d, d);
            float distance = energy / (90. * variance);
            float spatial = exp(-0.5 * max(dot(q, vec3(y*y, 2*y*x, x*x)), 0.));
            float weight = spatial / (1. + distance*distance);
            float dy = dot(delta, vec3(1./3.));
            sum += weight * delta;
            mass += weight;
            second += weight * dy * dy;
        }
    }
    vec3 shift = sum / mass;
    float dy = dot(shift, vec3(1./3.));
    float power = max(second / mass - dy*dy, 0.);
    float restore = WienerStrength * power / (power + variance);
    imageStore(Output, p, vec4(center + shift - restore * dy, 1.));
}
