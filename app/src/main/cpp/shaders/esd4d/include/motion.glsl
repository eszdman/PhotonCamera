#if FLOW
// Grayscale luma of the guidance image (base texture), computed right here
// with a dot product - no separate luminance pass needed.
float luma(vec4 c) {
    return dot(c, vec4(0.25));
}
vec2 guidedMotion(sampler2D guide, ivec2 xy, ivec2 outSize, vec4 bayerBase) {
    // Guided upsampling of the dense flow field (high-res guide + low-res
    // nearest flow), radius 2, eps 3e-4. Local linear model q = a*I + b is fit
    // per output pixel from 5x5-window sums of the full-res guide (I, I^2) and
    // the piecewise-constant (nearest block) low-res flow (p, I*p). A,B are
    // NOT re-averaged over the window (single-window fit).
    ivec2 flowSize = textureSize(Motion, 0);
    float curLuma = luma(bayerBase);
    vec2 windowP = vec2(0.0);
    vec2 windowIP = vec2(0.0);
    float windowI = 0.0, windowI2 = 0.0;
    for (int dy = -2; dy <= 2; dy++) {
        for (int dx = -2; dx <= 2; dx++) {
            ivec2 q = clamp(xy + ivec2(dx, dy), ivec2(0), outSize - ivec2(1));
            float I = luma(texelFetch(guide, q, 0));       // full-res guide
            vec2 flowPosF = (vec2(q) + vec2(0.5)) / vec2(rawHalf) * vec2(flowSize);
            ivec2 bl = clamp(ivec2(floor(flowPosF)), ivec2(0), flowSize - ivec2(1));
            vec2 p = texelFetch(Motion, bl, 0).xy; // nearest low-res flow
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
#else
const ivec2 shift = ivec2(0); // callers supply one frame's field

vec2 vec4ToAlignment(vec4 alignment) {
    // Round the integer part: rgba16f precision reconstructs floor(v)/rawHalf
    // as e.g. 1.9998 and truncation would bias offsets by -1px. The fract
    // part is retained for gyro composition and Halide subpixel sampling.
    return floor(alignment.xy * vec2(rawHalf) + vec2(0.5)) + alignment.zw;
}

vec2 tileMotion(ivec2 xy) {
    // Halide's overlapped patch spans 2*tileSize raw pixels. Its first
    // vector belongs at tileSize-0.5, not the patch origin. Interpolate the
    // motion at this Bayer quad's center, then reconstruct the CFA once.
    // Mixing four separately warped images otherwise widens edges whenever
    // neighboring estimates differ, even for a smooth physical motion field.
    vec2 grid = (2.0*vec2(xy) - vec2(cfaShift) + 1.0) / float(tileSize) - 1.0;
    ivec2 cell = ivec2(floor(grid));
    vec2 fraction = fract(grid);
    vec2 motion[4];
    for (int i=0; i<4; ++i) {
        ivec2 at = clamp(cell + ivec2(i%2,i/2),ivec2(0),alignmentSize-1);
        motion[i] = vec4ToAlignment(texelFetch(Motion,at+shift,0));
    }
    return mix(mix(motion[0],motion[1],fraction.x),
               mix(motion[2],motion[3],fraction.x),fraction.y);
}
#endif
