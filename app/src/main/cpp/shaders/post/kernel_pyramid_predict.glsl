precision highp float;
precision highp int;
precision highp sampler2D;
#include "kernel_pyramid_support.glsl"

uniform sampler2D Source;
uniform sampler2D KernelsMap;
uniform sampler2D Context;
uniform vec2 NoiseModel;
uniform vec2 MapOrigin;
uniform vec2 MapExtent;
out vec4 Output;
#include "kernel_nlm_map.glsl"
const ivec2 axes[4] = ivec2[4](ivec2(1, 0), ivec2(0, 1), ivec2(1, 1), ivec2(-1, 1));
const vec3 luma = vec3(.2126, .7152, .0722);
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec3 moment = kernelPrecision(vec2(p) + .5);
    moment /= max(moment.x + moment.z, 1e-6);
    vec3 pred = vec3(0.);
    float mass = 0., spread = 0.;
    for (int i = 0; i < 4; ++i) {
        ivec2 d = axes[i];
        vec3 a = texelFetch(Source, p - d, 0).rgb, b = texelFetch(Source, p + d, 0).rgb;
        vec3 c = texelFetch(Source, p - 3 * d, 0).rgb, e = texelFetch(Source, p + 3 * d, 0).rgb;
        vec3 expected = .375 * (a + b) + .125 * (c + e);
        float variance = max(1e-10, dot(luma, expected) * NoiseModel.x + NoiseModel.y);
        vec3 diff = a - b;
        float error = dot(diff, diff) + .35 * (dot(a - c, a - c) + dot(b - e, b - e));
        vec2 u = normalize(vec2(d.y, d.x));
        float spatial = exp(-2. * dot(moment, vec3(u.x * u.x, 2. * u.x * u.y, u.y * u.y)));
        float w = spatial / (1. + error / (10. * variance));
        pred += w * w * expected;
        mass += w * w;
        spread += w * w * error;
    }
    pred /= max(mass, 1e-20);
    vec3 residual = texelFetch(Source, p, 0).rgb - pred;
    float variance = max(1e-10, dot(luma, pred) * NoiseModel.x + NoiseModel.y);
    float evidence = texture(Context, gl_FragCoord.xy / (4. * vec2(textureSize(Context, 0)))).r;
    float support = textureSupport(evidence);
    float scaled = dot(residual, residual) / (24. * variance + 2. * spread / max(mass, 1e-20));
    // Suppress center-only excursions smoothly, before forming coarse levels.
    float keep = 1. / (1. + scaled * scaled * scaled);
    // In textured patches preserve supported excursions; extreme isolated centers still decay.
    float wide = scaled * (1. - support) / (1. + 8. * support);
    Output = vec4(pred + residual * mix(keep, 1. / (1. + wide * wide), support * support), 1.);
}
