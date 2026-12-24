// White/black-level normalized fp16 raw.
uniform sampler2D InputBuffer;
uniform sampler2D GainMap;
uniform sampler2D Kodak;
uniform ivec2 RawSize;
uniform vec2 RawInvSize;
uniform vec4 blackLevel;
uniform vec3 whitePoint;
uniform int CfaPattern;
uniform int MinimalInd;
uniform int QuadBayer;
#define RGBLAYOUT 0
#define TESTPATTERN 0
// smooth test pattern selector when TESTPATTERN == 1
// All patterns mix a white component into the hue so that every channel
// reaches the clip point -> saturated color transitions to pure white.
//   0 = gray ramp along x, 0..3 (neutral clipping check)
//   1 = hue ramp along x, luminance 0..3 along y (all hues -> white)
//   2 = constant-hue luminance ramps (hue varies smoothly with y, ramp 0..3 along x)
//   3 = radial hue sweep / cone (hue from angle, luminance from radius, clipped rim)
#define TP 2
// white component mixed into each hue [0..1]; 1/3 is the min that reaches white at l=3
const float WHITE = 0.7;
uniform ivec2 OFFSET;
// inpaint-opposed highlight reconstruction (port of darktable's
// _process_opposed): clipped photosites are inpainted from their opposed
// colours; Chrominance is the global per-channel offset measured on the
// unclipped ring around clipped areas
uniform int ReconstructHighlights;
uniform float HLCLIP;
#include <utils/import_interpolation.glsl>

vec3 hue2rgb(float h) {
    h = fract(h);
    h *= 6.0;
    if (h < 1.0) return vec3(1.0, h, 0.0);
    if (h < 2.0) return vec3(2.0 - h, 1.0, 0.0);
    if (h < 3.0) return vec3(0.0, 1.0, h - 2.0);
    if (h < 4.0) return vec3(0.0, 4.0 - h, 1.0);
    if (h < 5.0) return vec3(h - 4.0, 0.0, 1.0);
    return vec3(1.0, 0.0, 6.0 - h);
}
#if RGBLAYOUT == 1
out vec3 Output;
#else
out vec4 Output;
#endif

uniform vec3 Chrominance;

// channel (0=R,1=G,2=B) of the raw photosite p, same anchoring as main()
int hlFcol(ivec2 p) {
    ivec2 ph = ivec2(CfaPattern % 2, CfaPattern / 2);
    ivec2 f = (QuadBayer == 1) ? (((p - ph * 2) / 2) & 1) : ((p - ph) & 1);
    return (f.x + f.y == 1) ? 1 : (f.x == 0 ? 0 : 2);
}

// normalized white-balanced value of a raw sample, same space as OpposedChroma
float hlNorm(float rv, int c) {
    // Prevent dynamic vector indexing issues on some mobile drivers and safeguard divisors
    float lvlC = (c == 0) ? blackLevel.r : ((c == 1) ? (blackLevel.g + blackLevel.b) * 0.5 : blackLevel.a);
    float wpC  = (c == 0) ? whitePoint.r : ((c == 1) ? whitePoint.g : whitePoint.b);

    return max(0.0, (rv - lvlC) / max(1.0 - lvlC, 1e-4) / max(wpC, 1e-4));
}

// opposed-colour estimate for channel c from the 3x3 photosite neighbourhood
// centred on p, averaged in cube-root space
float hlRefavg(ivec2 p, int c) {
    ivec2 lo = max(p - ivec2(1), ivec2(0));
    ivec2 hi = min(p + ivec2(1), RawSize - ivec2(1));
    
    // Unrolled arrays to prevent dynamic indexing bugs on mobile GPUs
    float sumR = 0.0, sumG = 0.0, sumB = 0.0;
    float cntR = 0.0, cntG = 0.0, cntB = 0.0;
    
    for (int dy = lo.y; dy <= hi.y; dy++) {
        for (int dx = lo.x; dx <= hi.x; dx++) {
            int cc = hlFcol(ivec2(dx, dy));
            float v = hlNorm(texelFetch(InputBuffer, ivec2(dx, dy), 0).x, cc);
            if (cc == 0) {
                sumR += v; cntR += 1.0;
            } else if (cc == 1) {
                sumG += v; cntG += 1.0;
            } else {
                sumB += v; cntB += 1.0;
            }
        }
    }
    
    // Safeguard pow() base against negative or zero values causing NaN
    float m0 = cntR > 0.0 ? pow(max(sumR / cntR, 1e-6), 1.0 / 3.0) : 0.0;
    float m1 = cntG > 0.0 ? pow(max(sumG / cntG, 1e-6), 1.0 / 3.0) : 0.0;
    float m2 = cntB > 0.0 ? pow(max(sumB / cntB, 1e-6), 1.0 / 3.0) : 0.0;
    
    float opp = c == 0 ? 0.5 * (m1 + m2) : (c == 1 ? 0.5 * (m0 + m2) : 0.5 * (m0 + m1));
    return opp * opp * opp;
}


#if TESTPATTERN == 1
vec3 testColor(ivec2 xy) {
    ivec2 diag = ivec2(xy.x+xy.y,xy.x-xy.y);
    float t = float(xy.x)*RawInvSize.x;
    float u = float(xy.y)*RawInvSize.y;
    vec3 col2;
    float l;
    vec3 base;
    #if TP == 0
        // gray smooth ramp along x, 0..3
        l = t*3.0;
        col2 = vec3(l);
    #elif TP == 1
        // hue ramp along x, luminance 0..3 along y
        base = mix(vec3(1.0), hue2rgb(t), 1.0-WHITE);
        l = u*3.0;
        col2 = base*l;
    #elif TP == 2
        // constant-hue luminance ramps: hue smooth with y, ramp 0..3 along x
        base = mix(vec3(1.0), hue2rgb(u), 1.0-WHITE);
        l = t*3.0;
        col2 = base*l;
    #elif TP == 3
        // radial hue sweep: hue from angle, luminance from radius, clipped rim
        vec2 c = (vec2(xy)+vec2(0.5))*vec2(RawInvSize);
        float ang = atan(c.y-0.5, c.x-0.5)/6.28318530718 + 0.5;
        base = mix(vec3(1.0), hue2rgb(ang), 1.0-WHITE);
        l = min(length(c-vec2(0.5))*2.2, 3.0);
        col2 = base*l;
    #endif
    return col2;
}
#endif

vec3 gainsAt(ivec2 xy) {
    vec4 gains;
    // GainMap has already been resampled to this RAW buffer's crop.
    gains = texture(GainMap, vec2(xy)*vec2(RawInvSize));
    gains.rgb = vec3(gains.r,(gains.g+gains.b)/2.0,gains.a);
    // Prevent division by zero
    gains.rgb /= max(dot(gains.rgb,vec3(1.0/3.0)), 1e-4);
    return gains.rgb;
}

#if RGBLAYOUT == 1
void main() {
    ivec2 xy = ivec2(gl_FragCoord.xy) + ivec2(0, yOffset) - OFFSET;
    ivec2 phase = ivec2(CfaPattern % 2, CfaPattern / 2);
    xy += phase;
    if (QuadBayer == 1) xy += phase * 2;
    vec3 gains = gainsAt(xy);
    vec3 level = vec3(blackLevel.r, (blackLevel.g+blackLevel.b)/2.0, blackLevel.a);
    vec3 hlRGB = texelFetch(InputBuffer, (xy), 0).rgb;
    hlRGB = (hlRGB - level.rgb)/(vec3(1.0)-level.rgb);
    if (ReconstructHighlights != 0) {
        vec3 u = max(hlRGB, vec3(0.0));
        // Safeguard pow() base against negative or zero values
        vec3 roots = mix(vec3(0.0), pow(max(u, vec3(1e-6)), vec3(1.0/3.0)), step(vec3(1e-6), u));
        vec3 opp = vec3(0.5*(roots.g+roots.b), 0.5*(roots.r+roots.b), 0.5*(roots.r+roots.g));
        vec3 rec = max(u, opp*opp*opp + Chrominance);
        hlRGB = mix(u, rec, step(vec3(HLCLIP), u));
    }
    Output = gains.rgb*hlRGB;
#if TESTPATTERN == 1
    Output = testColor(xy);
#endif
}
#else
// Uploaded and repaired RAW rows are zero-padded to a whole texel. The CFA
// phase and crop may shift the first site across a packed texel boundary.
vec4 rawRow(ivec2 p) {
    if (p.y < 0 || p.y >= RawSize.y || p.x >= RawSize.x || p.x < -3) return vec4(0);
    ivec2 q = ivec2(p.x >> 2, p.y);
    vec4 a = p.x < 0 ? vec4(0) : block_InputBuffer(q);
    int shift = p.x & 3;
    if (shift == 0) return a;
    vec4 b = (q.x + 1) * 4 < RawSize.x ? block_InputBuffer(q + ivec2(1,0)) : vec4(0);
    if (shift == 1) return vec4(a.yzw, b.x);
    if (shift == 2) return vec4(a.zw, b.xy);
    return vec4(a.w, b.xyz);
}

vec4 channels(vec3 rgb, ivec4 c) {
    return mix(mix(vec4(rgb.b), vec4(rgb.r), equal(c, ivec4(0))), vec4(rgb.g), equal(c, ivec4(1)));
}

void main() {
    ivec2 dst = ivec2(gl_FragCoord.xy) * ivec2(4, 1) + ivec2(0, yOffset);
    const ivec4 lanes = ivec4(0, 1, 2, 3);
    ivec2 xy = dst - OFFSET;
    ivec2 phase = ivec2(CfaPattern % 2, CfaPattern / 2);
    ivec4 fx = (xy.x + lanes) % 2;
    int fy = xy.y % 2;
    xy += phase;
    if (QuadBayer == 1) {
        fx = ((xy.x + lanes) / 2) % 2;
        fy = (xy.y / 2) % 2;
        xy += phase * 2;
    }
    ivec4 c = fx + fy;
    vec4 level = channels(vec3(blackLevel.r, (blackLevel.g + blackLevel.b) * .5, blackLevel.a), c);
    vec4 balance = max(channels(whitePoint, c), vec4(1e-4));
    vec4 value = (rawRow(xy) - level) / max(1.0 - level, vec4(1e-4)) / balance;
    vec4 result;
    for (int i = 0; i < 4; ++i) {
        ivec2 p = xy + ivec2(i, 0);
        vec3 gains = gainsAt(p);
        float gain = c[i] == 0 ? gains.r : (c[i] == 1 ? gains.g : gains.b);
        if (ReconstructHighlights != 0 && value[i] >= HLCLIP) {
            float chroma = c[i] == 0 ? Chrominance.r : (c[i] == 1 ? Chrominance.g : Chrominance.b);
            result[i] = gain * max(value[i], hlRefavg(p, c[i]) + chroma);
        } else {
            result[i] = clamp(gain * value[i], 0.0, 1.0);
        }
#if TESTPATTERN == 1
        result[i] = abs(testColor(p)[c[i]]) * balance[i];
#endif
    }
    Output = mix(vec4(0), result, lessThan(dst.x + lanes, ivec4(RawSize.x)));
}
#endif
