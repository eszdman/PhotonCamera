precision highp float;
precision highp int;
precision highp sampler2D;
#include "kernel_patch_donors.glsl"
uniform sampler2D Descriptors;
uniform sampler2D Low;
uniform sampler2D Kept;
uniform sampler2D Raw;
layout(rgba16f, binding = 0) writeonly uniform image2D Delta;
uniform int OriginY;
uniform int FirstPatch;
uniform int PatchHeight;
// A 2x2 group of lanes shares the 32 donor weights for its four coefficient rows.
shared vec4 weights[8][16];
shared vec3 sums[4][16];
// Constant offsets let the mobile compiler schedule independent donor reads together.
struct Moments {
    vec4 guide, guideSquared, raw, rawSquared, rejected, guideRaw, guideRejected;
};
void accumulateDonor(ivec2 z, float w, inout Moments m) {
    vec4 low = texelFetch(Low, z, 0), raw = texelFetch(Raw, z, 0);
    vec4 rejected = raw - texelFetch(Kept, z, 0);
    m.guide += w * low;
    m.guideSquared += w * low * low;
    m.raw += w * raw;
    m.rawSquared += w * raw * raw;
    m.rejected += w * rejected;
    m.guideRaw += w * low * raw;
    m.guideRejected += w * low * rejected;
}
float donorWeight(ivec2 q, ivec2 size, vec4 stats, vec4 feature, inout vec3 sum) {
    float w = 0.;
    if (all(greaterThanEqual(q, ivec2(0))) && all(lessThan(q, size)) && q.y + OriginY / 2 < PatchHeight) {
        vec4 sampleStats = texelFetch(Descriptors, 2 * q + ivec2(1, 0), 0),
             df = texelFetch(Descriptors, 2 * q, 0) - feature;
        vec2 ds = sampleStats.xy - stats.xy;
        float dist = (dot(df, df) + dot(ds, ds)) / (2.2 * (stats.z * stats.z + sampleStats.z * sampleStats.z));
        w = 1. / (1. + dist * dist);
        sum += vec3(w, w * w, w * sampleStats.w);
    }
    return w;
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy) + ivec2(0, 2 * FirstPatch), patchPos = p / 2;
    ivec2 size = textureSize(Descriptors, 0) / 2, tile = ivec2(gl_LocalInvocationID.xy) / 2;
    int index = tile.y * 4 + tile.x, lane = (p.x & 1) + 2 * (p.y & 1);
    vec4 stats = texelFetch(Descriptors, 2 * patchPos + ivec2(1, 0), 0),
         feature = texelFetch(Descriptors, 2 * patchPos, 0);
    vec3 sum = vec3(0.);
    int radius = radii[lane];
    vec4 first, second;
    first.x = donorWeight(patchPos + radius * directions[0], size, stats, feature, sum);
    first.y = donorWeight(patchPos + radius * directions[1], size, stats, feature, sum);
    first.z = donorWeight(patchPos + radius * directions[2], size, stats, feature, sum);
    first.w = donorWeight(patchPos + radius * directions[3], size, stats, feature, sum);
    second.x = donorWeight(patchPos + radius * directions[4], size, stats, feature, sum);
    second.y = donorWeight(patchPos + radius * directions[5], size, stats, feature, sum);
    second.z = donorWeight(patchPos + radius * directions[6], size, stats, feature, sum);
    second.w = donorWeight(patchPos + radius * directions[7], size, stats, feature, sum);
    weights[2 * lane][index] = first;
    weights[2 * lane + 1][index] = second;
    sums[lane][index] = sum;
    barrier();
    if (any(greaterThanEqual(p, textureSize(Delta, 0)))) return;
    sum = sums[0][index] + sums[1][index] + sums[2][index] + sums[3][index];
    float mass = sum.x, inv = 1. / max(mass, 1e-8), excess = max(0., stats.w - sum.z * inv);
    float ask = texelFetch(Descriptors, 2 * patchPos + ivec2(0, 1), 0).r * excess * excess /
                (excess * excess + .075 * .075);
    if (ask == 0.) {
        imageStore(Delta, p, vec4(0.));
        return;
    }
    const vec4 zero = vec4(0.);
    Moments m = Moments(zero, zero, zero, zero, zero, zero, zero);
    for (int t = 0; t < 4; ++t) {
        int radius = 2 * radii[t];
        vec4 a = weights[2 * t][index], b = weights[2 * t + 1][index];
        accumulateDonor(p + radius * directions[0], a.x, m);
        accumulateDonor(p + radius * directions[1], a.y, m);
        accumulateDonor(p + radius * directions[2], a.z, m);
        accumulateDonor(p + radius * directions[3], a.w, m);
        accumulateDonor(p + radius * directions[4], b.x, m);
        accumulateDonor(p + radius * directions[5], b.y, m);
        accumulateDonor(p + radius * directions[6], b.z, m);
        accumulateDonor(p + radius * directions[7], b.w, m);
    }
    vec4 low = m.guide * inv, obs = m.raw * inv, rej = m.rejected * inv;
    vec4 scatter = max(m.rawSquared * inv - obs * obs, 0.);
    vec4 ridge = max(m.guideSquared * inv - low * low, 0.) + .04 * stats.z * stats.z;
    vec4 phase = texelFetch(Low, p, 0) - low;
    rej += phase * clamp((m.guideRejected * inv - low * rej) / ridge, -2., 2.);
    obs += phase * clamp((m.guideRaw * inv - low * obs) / ridge, -3., 3.);
    vec4 agreement = obs * obs / (obs * obs + 2. * scatter * min(1., sum.y * inv * inv) + 1e-14);
    vec4 kept = texelFetch(Kept, p, 0);
    vec4 correction = ask * mass / (mass + 4.) * (2.3 * agreement * (obs + (1. - ask) * rej) - kept);
    if ((p.x & 1) == 0 && (p.y & 1) == 0) correction.x = 0.;
    imageStore(Delta, p, correction);
}
