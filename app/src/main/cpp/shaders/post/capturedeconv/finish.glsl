#define PACKED 0
#include "highlight_edge.glsl"
#include <utils/import_capturedeconv_gaussian.glsl>
uniform sampler2D InputBuffer;
uniform sampler2D EstimateBuffer;
uniform sampler2D MaskBuffer;
uniform sampler2D LocalMaskBuffer;
uniform ivec2 validSize;
uniform int originY;
uniform int maskOriginY;
uniform int outputY;
uniform int outputRows;
uniform float amount;
uniform int useMask;
uniform float clipLevel;
layout(rgba16f, binding = 0) writeonly uniform image2D OutputBuffer;
const vec3 LUMA = vec3(0.212671, 0.715160, 0.072169);
vec3 rgbAt(ivec2 p) {
    return texelFetch(InputBuffer, clamp(p, ivec2(0), textureSize(InputBuffer, 0) - 1), 0).rgb;
}
vec4 maskRow(ivec2 q, int dy) {
    return texelFetch(MaskBuffer, ivec2(q.x, clamp(q.y + dy, 0, validSize.y - 1)), 0);
}

void main() {
    ivec2 local = ivec2(gl_GlobalInvocationID.xy);
#if PACKED
    const int lanes = 4;
#else
    const int lanes = 1;
#endif
    if (local.x * lanes >= validSize.x || local.y >= outputRows) return;
    ivec2 q = local + ivec2(0, outputY - maskOriginY);
    vec4 blend = vec4(amount);
    if (useMask != 0) {
        vec4 smoothed = vec4(0.0);
        smoothed += maskGaussian[6] * maskRow(q, -6);
        smoothed += maskGaussian[5] * maskRow(q, -5);
        smoothed += maskGaussian[4] * maskRow(q, -4);
        smoothed += maskGaussian[3] * maskRow(q, -3);
        smoothed += maskGaussian[2] * maskRow(q, -2);
        smoothed += maskGaussian[1] * maskRow(q, -1);
        smoothed += maskGaussian[0] * maskRow(q, 0);
        smoothed += maskGaussian[1] * maskRow(q, 1);
        smoothed += maskGaussian[2] * maskRow(q, 2);
        smoothed += maskGaussian[3] * maskRow(q, 3);
        smoothed += maskGaussian[4] * maskRow(q, 4);
        smoothed += maskGaussian[5] * maskRow(q, 5);
        smoothed += maskGaussian[6] * maskRow(q, 6);
        // The local mask already rejects clipped pixels and their neighbourhood.
        blend *= min(smoothed, texelFetch(LocalMaskBuffer, q, 0));
    }
    vec4 estimates = texelFetch(EstimateBuffer, local + ivec2(0, outputY - originY), 0);
    for (int lane = 0; lane < lanes; ++lane) {
        ivec2 p = ivec2(local.x * lanes + lane, local.y + outputY);
        if (p.x >= validSize.x) break;
        vec4 original = texelFetch(InputBuffer, p, 0);
        float before = dot(original.rgb, LUMA);
        float strength = blend[lane];
        if (useMask == 0) {
            float peak = before;
            for (int y = -2; y <= 2; ++y) for (int x = -2; x <= 2; ++x) {
                if (x*x + y*y > 5) continue;
                vec3 rgb = rgbAt(p + ivec2(x, y));
                peak = max(peak, dot(rgb, LUMA));
                if (max(rgb.r, max(rgb.g, rgb.b)) >= 0.95 * clipLevel) strength = 0.0;
            }
            strength *= recoveredEdgeWeight(clipLevel, before, peak - before);
        }
        float gain = before > 1e-7 ? mix(1.0, estimates[lane] / before, strength) : 1.0;
        imageStore(OutputBuffer, p, vec4(original.rgb * gain, original.a));
    }
}
