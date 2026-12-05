#define PACKED 0
#define LAYOUT //
LAYOUT
precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D InputBuffer;
uniform int originY;
uniform ivec2 validSize;
uniform float contrastRatio;
uniform vec2 noiseModel;
uniform float clipLevel;
layout(rgba16f, binding = 0) writeonly uniform highp image2D OutputBuffer;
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
float maskAt(ivec2 p) {
    if (contrastRatio >= 1.0) return 0.0;
    vec4 positive = vec4(luminanceAt(p+ivec2(1,0)), luminanceAt(p+ivec2(0,1)),
                          luminanceAt(p+ivec2(2,0)), luminanceAt(p+ivec2(0,2)));
    vec4 negative = vec4(luminanceAt(p-ivec2(1,0)), luminanceAt(p-ivec2(0,1)),
                          luminanceAt(p-ivec2(2,0)), luminanceAt(p-ivec2(0,2)));
    vec4 gradient = positive - negative;
    float energy = dot(gradient, gradient);
    // Each gradient is a difference of two samples: add their variances.
    // The scalar model deliberately avoids assuming independent RGB channels
    // after demosaicing, which would underestimate correlated luminance noise.
    float noiseEnergy = noiseModel.x * dot(positive + negative, vec4(1.0)) + 8.0 * noiseModel.y;
    float confidence = max(energy - noiseEnergy, 0.0) / max(energy + noiseEnergy, 1e-20);
    float blend = smoothstep(contrastRatio, contrastRatio + 0.5*(1.0-contrastRatio), confidence);
    int i = (p.y - 2) * tileWidth + p.x;
    uint outer = (verticalClip[i - 2] | verticalClip[i + 2]) & 1u;
    uint inner = (verticalClip[i - 1] | verticalClip[i] | verticalClip[i + 1]) & 2u;
    if ((inner | outer) != 0u) return 0.0;
    return blend;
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
