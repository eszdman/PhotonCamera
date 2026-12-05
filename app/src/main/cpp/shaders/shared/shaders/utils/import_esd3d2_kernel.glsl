//
// Created by eszdman on 23.11.2026.
//

#define ESD_RADIUS_MODE 0
#if ESD_RADIUS_MODE == 2
const vec3 lumaCoefficients = vec3(0.25, 0.5, 0.25);
// Max Kernel is validated at 51, so the outermost ring is 25.
float ringSupport[26];
float centerGuide;

float guideLuma(ivec2 xy) {
    vec2 parts = texelFetch(GradBuffer, xy, 0).ba;
    return parts.x + parts.y;
}

void prepareRings(ivec2 xy, vec3 reference) {
    centerGuide = guideLuma(xy);
    float centerY = dot(reference, lumaCoefficients);
    float variance = max(1e-12, NOISEO + NOISES * max(centerY, 0.0));
    ringSupport[0] = 1.0;
    for (int r = 1; r <= kernelRadius; ++r) {
        float mean = 0.0;
        for (int x = -1; x <= 1; ++x)
            for (int y = -1; y <= 1; ++y)
                if (x != 0 || y != 0)
                    mean += dot(texelFetch(InputBuffer, xy + ivec2(x,y)*r, 0).rgb, lumaCoefficients) / 8.0;
        float delta = mean - centerY;
        float z2 = delta * delta / (0.75 * variance);
        ringSupport[r] = min(ringSupport[r-1], 1.0 / (1.0 + z2*z2));
    }
}
#endif

// Four mirrored taps form one symmetric-nearest-neighbor group.
struct SteeredKernel {
    ivec2 center;
    vec3 raw, reference;
    vec2 tangent;
    float coherence, lumaVariance, chromaVariance;
};

struct FilterSum {
    vec3 luma, chroma;
    float lumaWeight, chromaWeight;
};

vec4 distances(mat4x3 colors, vec3 reference) {
    return vec4(length(abs(colors[0] - reference)), length(abs(colors[1] - reference)),
                length(abs(colors[2] - reference)), length(abs(colors[3] - reference)));
}

void filterGroup(SteeredKernel k, int i, int j, inout FilterSum sum) {
    mat4x3 colors = mat4x3(texelFetch(InputBuffer, k.center + ivec2( i,  j), 0).rgb,
                           texelFetch(InputBuffer, k.center + ivec2(-i, -j), 0).rgb,
                           texelFetch(InputBuffer, k.center + ivec2( i, -j), 0).rgb,
                           texelFetch(InputBuffer, k.center + ivec2(-i,  j), 0).rgb);
    vec4 d = distances(colors, k.reference);
    vec4 w = 1.0 - d*d / (d*d + k.lumaVariance);
#if ESD_CONSENSUS
    vec4 d0 = distances(colors, k.raw);
    w *= 1.0 - d0*d0 / (d0*d0 + k.lumaVariance);
#endif
    float floorWeight = min(min(min(w.x, w.y), w.z), w.w);
    vec4 relative = w - floorWeight;
    relative /= length(relative) + 0.000001;
    w *= relative;

#if ESD_RADIUS_MODE == 1
    w *= exp(-0.5 * float(i*i + j*j) / (1.5 * 1.5));
#elif ESD_RADIUS_MODE == 2
    vec4 sampleY = transpose(colors) * lumaCoefficients;
    if (i != 0 || j != 0) {
        float referenceY = dot(k.reference, lumaCoefficients);
        vec4 diff = sampleY - referenceY;
        vec4 z2 = diff*diff / max(1e-12, NOISEO + NOISES * max(referenceY, 0.0));
        float worst = max(max(z2.x,z2.y), max(z2.z,z2.w));
        // Allow a quartet of good, equal matches to contribute.
        w += vec4(1.25 / (1.0 + 0.5*worst*worst));
    }
    w *= ringSupport[max(i,j)];
#endif
    float projected = float(i)*k.tangent.x + float(j)*k.tangent.y;
    float spatial = mix(normpdf(float(i), KERNELSIZE) * normpdf(float(j), KERNELSIZE),
                        normpdf(projected, KERNELSIZE), k.coherence);
#if ESD_RADIUS_MODE == 2
    vec4 delta = vec4(guideLuma(k.center + ivec2(i,j)), guideLuma(k.center - ivec2(i,j)),
                      guideLuma(k.center + ivec2(i,-j)), guideLuma(k.center + ivec2(-i,j))) - centerGuide;
    vec4 d2 = delta*delta;
    delta *= d2 / (d2 + 0.6*max(1e-10, NOISEO + NOISES*centerGuide));
    vec4 rawDelta = sampleY - dot(k.raw, lumaCoefficients);
    // Move each contribution toward the center only as far as its actual luma difference.
    vec4 correction = clamp(0.8*delta, min(rawDelta,vec4(0.0)), max(rawDelta,vec4(0.0)));
    sum.luma -= vec3(spatial * dot(correction,w));
#endif
    sum.luma += spatial * colors * w;
    sum.lumaWeight += dot(vec4(spatial), w);
#if ESD_RADIUS_MODE == 0
    if (k.chromaVariance != k.lumaVariance)
#endif
    {
        vec4 wc = 1.0 - d*d / (d*d + k.chromaVariance);
#if ESD_CONSENSUS
        wc *= 1.0 - d0*d0 / (d0*d0 + k.chromaVariance);
#endif
        vec4 relativeChroma = wc - floorWeight;
        relativeChroma /= length(relativeChroma) + 0.000001;
        wc *= relativeChroma;
        sum.chroma += spatial * colors * wc;
        sum.chromaWeight += dot(vec4(spatial), wc);
    }
}

void filterWindow(SteeredKernel k, inout FilterSum sum) {
#if ESD_PEEL_AXES
    // On each axis the four offsets address only two texels. Keep the center
    // in the first loop and accumulate every group in the original order.
    for (int j = 0; j <= kernelRadius; ++j)
        filterGroup(k, 0, j, sum);
    for (int i = 1; i <= kernelRadius; ++i) {
        filterGroup(k, i, 0, sum);
        for (int j = 1; j <= kernelRadius; ++j)
            filterGroup(k, i, j, sum);
    }
#else
    for (int i = 0; i <= kernelRadius; ++i)
        for (int j = 0; j <= kernelRadius; ++j)
            filterGroup(k, i, j, sum);
#endif
}
