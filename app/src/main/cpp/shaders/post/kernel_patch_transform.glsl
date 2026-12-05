precision highp float;
precision highp int;
precision highp sampler2D;
#include "kernel_patch_basis.glsl"
uniform sampler2D Base;
uniform sampler2D Info;
layout(std430, binding = 0) buffer Counts { float countValues[]; };
layout(rgba16f, binding = 0) writeonly uniform image2D LowImage;
layout(rgba16f, binding = 1) writeonly uniform image2D KeptImage;
layout(rgba16f, binding = 2) writeonly uniform image2D RawImage;
layout(rgba16f, binding = 3) writeonly uniform image2D Descriptors;
uniform int OriginY;
uniform ivec2 Shift;
uniform ivec2 SupportSize;
uniform vec2 Noise;
uniform vec3 Gains;
uniform float Frames;
void main() {
    ivec2 p = 2 * ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(p, textureSize(LowImage, 0)))) return;
    vec4 lowRows[4], keptRows[4], rawRows[4];
    vec3 mean = vec3(0.);
    vec2 support = vec2(0.);
    float count = 0.;
    for (int j = 0; j < 4; ++j) {
        vec4 low = vec4(0.), kept = vec4(0.), raw = vec4(0.);
        for (int i = 0; i < 4; ++i) {
            ivec2 q = p + ivec2(i, j + OriginY);
            vec4 info = texelFetch(Info, q, 0);
            vec3 rgb = texelFetch(Base, q, 0).rgb;
            vec4 b = column(i);
            low += b * (dot(rgb, lum) - info.r);
            kept += b * info.r;
            raw += b * info.g;
            mean += rgb;
            support += info.ba;
            ivec2 cell = clamp((q + Shift) / 2, ivec2(0), SupportSize - 1);
            count += max(countValues[cell.y * SupportSize.x + cell.x], 1.);
        }
        lowRows[j] = low;
        keptRows[j] = kept;
        rawRows[j] = raw;
    }
    vec4 features = vec4(0.), stats = vec4(0.);
    for (int k = 0; k < 4; ++k) {
        vec4 low = vec4(0.), kept = vec4(0.), raw = vec4(0.);
        for (int j = 0; j < 4; ++j) {
            low += basis[k][j] * lowRows[j];
            kept += basis[k][j] * keptRows[j];
            raw += basis[k][j] * rawRows[j];
        }
        ivec2 dst = p + ivec2(k & 1, k / 2);
        imageStore(LowImage, dst, low);
        imageStore(KeptImage, dst, kept);
        imageStore(RawImage, dst, raw);
        vec4 f = .85 * (low + kept);
        if (k == 0) {
            features.xy = vec2(.45 * low.x, f.y);
            stats.x = f.z;
        } else if (k == 1) {
            features.zw = f.xy;
        } else if (k == 2) {
            stats.y = f.x;
        }
    }
    stats.z = sqrt(max(dot(vec3(.25, .5, .25), Noise.x * mean / 16. * Gains + Noise.y * Gains * Gains), 1e-10));
    stats.w = support.y / 16.;
    float missing = 1. - support.x / 16.;
    float prior = missing * missing / (missing * missing + .0016 / max(.05, count / (16. * Frames)));
    imageStore(Descriptors, p, features);
    imageStore(Descriptors, p + ivec2(1, 0), stats);
    imageStore(Descriptors, p + ivec2(0, 1), vec4(prior));
}
