#define PACKED 0
#include "highlight_edge.glsl"
uniform sampler2D InputBuffer;
uniform int originY;
uniform ivec2 validSize;
uniform float contrastRatio;
uniform vec2 noiseModel;
uniform float clipLevel;
layout(rgba16f, binding = 0) writeonly uniform image2D OutputBuffer;
const vec3 LUMA = vec3(0.212671, 0.715160, 0.072169);
// Cache the luminance and clipping decision once for all overlapping masks.
#if PACKED
const int pixelsPerLane = 4;
#else
const int pixelsPerLane = 1;
#endif
const int tileWidth = int(gl_WorkGroupSize.x) * pixelsPerLane + 4;
const int tileHeight = int(gl_WorkGroupSize.y) + 4;
shared float luma[tileWidth * tileHeight];
shared uint clipped[tileWidth * tileHeight];
shared uint verticalClip[tileWidth * int(gl_WorkGroupSize.y)];

void loadTile() {
    ivec2 origin = ivec2(gl_WorkGroupID.xy * gl_WorkGroupSize.xy) * ivec2(pixelsPerLane, 1);
    origin += ivec2(-2, originY - 2);
    for (int i = int(gl_LocalInvocationIndex); i < tileWidth * tileHeight;
         i += int(gl_WorkGroupSize.x * gl_WorkGroupSize.y)) {
        ivec2 q = clamp(origin + ivec2(i % tileWidth, i / tileWidth), ivec2(0), textureSize(InputBuffer, 0) - 1);
        vec3 rgb = texelFetch(InputBuffer, q, 0).rgb;
        luma[i] = max(dot(rgb, LUMA), 0.0);
        clipped[i] = max(rgb.r, max(rgb.g, rgb.b)) >= 0.95 * clipLevel ? 1u : 0u;
    }
    barrier();
    // The 21-pixel footprint has five rows in the middle three columns,
    // and three rows in the outer two. Reuse those column reductions.
    for (int i = int(gl_LocalInvocationIndex); i < tileWidth * int(gl_WorkGroupSize.y);
         i += int(gl_WorkGroupSize.x * gl_WorkGroupSize.y)) {
        uint shortColumn = clipped[i + tileWidth] | clipped[i + 2 * tileWidth] | clipped[i + 3 * tileWidth];
        uint longColumn = shortColumn | clipped[i] | clipped[i + 4 * tileWidth];
        verticalClip[i] = shortColumn | (longColumn << 1);
    }
    barrier();
}
float luminanceAt(ivec2 p) { return luma[p.y * tileWidth + p.x]; }

float contrastBlend(float confidence) {
    // Keep the old ramp's 50% point at ratio + (1 - ratio) / 4. Squared
    // odds give a soft toe above the noise floor and a gradual shoulder.
    float headroom = 0.75 * (1.0 - contrastRatio);
    float signal = confidence * headroom;
    float noise = (1.0 - confidence) * (1.0 - headroom);
    return signal * signal / max(signal * signal + noise * noise, 1e-20);
}

float maskAt(ivec2 p) {
    if (contrastRatio >= 1.0) return 0.0;
    int i = (p.y - 2) * tileWidth + p.x;
    uint outer = (verticalClip[i - 2] | verticalClip[i + 2]) & 1u;
    uint inner = (verticalClip[i - 1] | verticalClip[i] | verticalClip[i + 1]) & 2u;
    if ((inner | outer) != 0u) return 0.0;

    // Estimate variance over the same 21-pixel footprint as the clip test.
    // Center first to avoid cancellation on bright, nearly uniform surfaces.
    float center = luminanceAt(p);
    float sum = 0.0, squares = 0.0, peakDelta = 0.0;
    for (int y = -2; y <= 2; ++y) {
        ivec2 q = p + ivec2(0, y);
        vec3 d = vec3(luminanceAt(q - ivec2(1, 0)), luminanceAt(q),
                      luminanceAt(q + ivec2(1, 0))) - center;
        sum += dot(d, vec3(1.0));
        squares += dot(d, d);
        peakDelta = max(peakDelta, max(max(d.x, d.y), d.z));
        if (abs(y) < 2) {
            vec2 ends = vec2(luminanceAt(q - ivec2(2, 0)), luminanceAt(q + ivec2(2, 0))) - center;
            sum += ends.x + ends.y;
            squares += dot(ends, ends);
            peakDelta = max(peakDelta, max(ends.x, ends.y));
        }
    }
    float mean = center + sum / 21.0;
    float variance = max(squares - sum * sum / 21.0, 0.0) / 20.0;
    // Allow one standard error of sample variance for Gaussian noise (20 degrees of freedom).
    float noise = (noiseModel.x * mean + noiseModel.y) * (1.0 + sqrt(2.0 / 20.0));
    float confidence = max(variance - noise, 0.0) / max(variance + noise, 1e-20);
    return contrastBlend(confidence) * recoveredEdgeWeight(clipLevel, center, peakDelta);
}
void main() {
    loadTile();
    ivec2 outPos = ivec2(gl_GlobalInvocationID.xy);
    if (outPos.x * pixelsPerLane >= validSize.x || outPos.y >= validSize.y) return;
    ivec2 p = ivec2(gl_LocalInvocationID.xy) * ivec2(pixelsPerLane, 1) + 2;
#if PACKED
    imageStore(OutputBuffer, outPos, vec4(maskAt(p), maskAt(p + ivec2(1, 0)),
                                         maskAt(p + ivec2(2, 0)), maskAt(p + ivec2(3, 0))));
#else
    imageStore(OutputBuffer, outPos, vec4(maskAt(p)));
#endif
}
