//
// Created by eszdman on 19.08.2026.
//

#ifndef ESD4D_VULKAN
#define LAYOUT //
LAYOUT
precision highp float;
precision highp sampler2D;
precision highp image2D;
// Normalized fp16 raw input (Allocator.createF16 pre-normalizes on the CPU).
uniform highp sampler2D inTexture;
uniform highp sampler2D alignmentTexture;
//layout(r16ui, binding = 0) uniform highp readonly uimage2D inTexture;
layout(rgba16f, binding = 0) uniform highp readonly image2D avrTexture;
layout(rgba8, binding = 1) uniform highp readonly image2D hotPixTexture;
layout(rgba16f, binding = 2) uniform highp readonly image2D baseTexture;
layout(rgba16f, binding = 3) uniform highp writeonly image2D outTexture;
layout(rgba16f, binding = 4) uniform highp readonly image2D alterTexture;

uniform float minLevel;
uniform float exposure;
uniform float exposureLow;
uniform bool createDiff;
uniform float noiseS;
uniform float noiseO;
uniform ivec2 border;
uniform ivec2 shift;
uniform ivec2 alignmentSize;
uniform ivec2 rawHalf;
uniform vec4 analogBalance;
// Dense optical-flow alignment (FlowNet): the alignment texture holds per-pixel
// flow at the model's reduced resolution. The full frame was stretched onto the
// model grid, so the flow vector stored at texel m already describes rawHalf
// pixel m*scale. Sampling with the plain normalized uv of the current rawHalf
// pixel reads the displacement for that pixel directly.
#define TILE 2
#define CONCAT 1
#define M_PI 3.1415926535897932384626433832795
#define TILE_AL 16

#endif

// Grayscale luma of the guidance image (base texture), computed right here
// with a dot product - no separate luminance pass needed.
float luma(vec4 c) {
    return dot(c, vec4(0.25));
}
vec2 guidedMotion(ivec2 xy, ivec2 outSize, vec4 bayerBase) {
    // Guided upsampling of the dense flow field (high-res guide + low-res
    // nearest flow), radius 2, eps 3e-4. Local linear model q = a*I + b is fit
    // per output pixel from 5x5-window sums of the full-res guide (I, I^2) and
    // the piecewise-constant (nearest block) low-res flow (p, I*p). A,B are
    // NOT re-averaged over the window (single-window fit).
    ivec2 flowSize = textureSize(alignmentTexture, 0);
    float curLuma = luma(bayerBase);
    vec2 windowP = vec2(0.0);
    vec2 windowIP = vec2(0.0);
    float windowI = 0.0, windowI2 = 0.0;
    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) {
            ivec2 q = clamp(xy + ivec2(dx, dy), ivec2(0), outSize - ivec2(1));
            float I = luma(imageLoad(baseTexture, q));       // full-res guide
            vec2 flowPosF = (vec2(q) + vec2(0.5)) / vec2(rawHalf) * vec2(flowSize);
            ivec2 bl = clamp(ivec2(floor(flowPosF)), ivec2(0), flowSize - ivec2(1));
            vec2 p = texelFetch(alignmentTexture, bl, 0).xy; // nearest low-res flow
            windowI += I;
            windowI2 += I * I;
            windowP += p;
            windowIP += p * I;
        }
    }
    float meanI = windowI / 25.0;
    float meanI2 = windowI2 / 25.0;
    vec2 meanP = windowP / 25.0;
    vec2 meanIP = windowIP / 25.0;
    float varI = max(meanI2 - meanI * meanI, 0.0);
    vec2 cov = meanIP - meanI * meanP;
    vec2 a = cov / (varI + 3e-4);
    vec2 b = meanP - a * meanI;
    vec2 flowOut = a * curLuma + b;
    // The guided fit can return an integer translation one ULP toward zero.
    // Preserve that translation before the legacy integer lookup truncates it.
    vec2 nearest = round(flowOut);
    return mix(flowOut, nearest, lessThan(abs(flowOut-nearest), vec2(1e-5)));
}
#ifndef ESD4D_MOTION_ONLY
void main() {
    ivec2 xy = ivec2(gl_GlobalInvocationID.xy);
    ivec2 outSize = imageSize(outTexture);
    if (any(greaterThanEqual(xy,outSize))) return;
    vec4 bayerBase = imageLoad(baseTexture,xy);
    vec2 flowOut = guidedMotion(xy, outSize, bayerBase);
#ifdef CFA_COVERAGE
    vec4 bayerAlter = gatherCfa(xy, flowOut);
#else
    ivec2 align = ivec2(flowOut);
    ivec2 aligned = clamp(xy + align, ivec2(0), outSize - ivec2(1));
    vec4 bayerAlter = imageLoad(alterTexture, aligned);
#endif
    imageStore(outTexture, xy, clamp(bayerAlter*vec4(exposure), vec4(0.0), vec4(1.0)));
}
#endif
