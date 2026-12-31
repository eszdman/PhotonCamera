uniform ivec2 u_outsize;
uniform ivec2 u_outoff;
uniform ivec2 u_inner;
layout(binding = 0, rgba16f) writeonly uniform image2D img_out;

const int radius = 3;
const int halo = radius + 1;
const int stride = LW + 2 * halo;
const int count = stride * (LH + 2 * halo);
shared float guide[count];
shared float cfa[count];

// A small toe keeps the slope finite in shadows. Work in approximately
// perceptual units so that color differences scale with local brightness.
#ifndef TCA4PYR
const float toe = 0.0004;
float encode(float x) { return sqrt(max(x, 0.0) + toe); }
float decode(float x) { return max(sq(max(x, 0.0)) - toe, 0.0); }
#endif
float low(int i) {
    return .5 * guide[i] + .125 * (guide[i-1] + guide[i+1] + guide[i-stride] + guide[i+stride]);
}

#ifdef TCA_ALIAS
// Midpoint on the two-pixel CFA lattice: [-1,9,9,-1]/16. An aligned
// axis is an identity, so the separable filter works at both G and R/B.
float cubicWeight(int offset) {
    int a = abs(offset);
    return a == 0 ? 1.0 : (a == 1 ? .5625 : (a == 3 ? -.0625 : 0.0));
}
#endif

#ifdef TCA_PHASE
#include <amaze/tca_phase.glsl>
#endif

#ifdef TCA4PYR
#include <amaze/tca4pyr_field.glsl>
#include <amaze/tca4pyr_local.glsl>

void tensorTap(int j, inout vec3 tensor, inout float curvature) {
    vec2 v=vec2(guide[j+1]-guide[j-1],guide[j+stride]-guide[j-stride]);
    tensor+=v.xxy*v.xyy;
    curvature+=sq(guide[j]-low(j));
}
void tensorRow(int j, inout vec3 tensor, inout float curvature) {
    tensorTap(j-1,tensor,curvature);
    tensorTap(j,tensor,curvature);
    tensorTap(j+1,tensor,curvature);
}
#endif

void main() {
    ivec2 origin = ivec2(gl_WorkGroupID.xy) * ivec2(LW, LH) + u_inner - halo;
#ifdef TCA_PHASE
#ifdef TCA4PYR
    stageFields();
#endif
    // LW, the tile skirt and the halo are even, so every shared row starts on a pair.
    for (int i = 2 * int(gl_LocalInvocationIndex); i < count; i += 2 * LW * LH) {
        ivec2 q = origin + ivec2(i % stride, i / stride);
        vec4 pair = texelFetch(u_pair, ivec2(q.x >> 1, q.y), 0);
        guide[i] = encode(pair.x);
        cfa[i] = pair.y;
        guide[i+1] = encode(pair.z);
        cfa[i+1] = pair.w;
    }
#else
    for (int i = int(gl_LocalInvocationIndex); i < count; i += LW * LH) {
        ivec2 q = clamp(origin + ivec2(i % stride, i / stride), ivec2(0), u_size - 1);
        cfa[i] = texelFetch(u_grad, q, 0).a;
        guide[i] = encode(texelFetch(u_green, q, 0).r);
    }
#endif
    barrier();
#ifdef TCA_PHASE
    stageRB();
    barrier();
    // Keep the two checkerboard phases in separate 64-lane halves.
    int id = int(gl_LocalInvocationIndex);
    int row = (id / (LW/2)) % LH;
    bool atGreen = id >= LW*LH/2;
    int col = 2 * (id % (LW/2)) + ((row & 1) ^ int(atGreen));
    ivec2 o = origin + halo - u_inner + ivec2(col, row);
#else
    ivec2 o = ivec2(gl_GlobalInvocationID.xy);
#endif
    if (any(greaterThanEqual(o, u_outsize))) return;
    ivec2 p = o + u_inner;
    int center = (p.y - origin.y) * stride + p.x - origin.x;
    float g = guide[center], ref = low(center);
    int channel = FC(p.y, p.x);

    // Tensor of the provisional green. Project displacements on its
    // anisotropic part directly, without finding an angle at flat sites.
    vec3 tensor = vec3(0.0);
#ifdef TCA_ALIAS
    float curvature = 0.0;
    vec2 cubic = vec2(0.0);
    vec2 broad = vec2(0.0), support = vec2(0.0);
#endif
#ifdef TCA4PYR
    tensorRow(center-stride,tensor,curvature);
    tensorRow(center,tensor,curvature);
    tensorRow(center+stride,tensor,curvature);
#else
    for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x) {
        int j = center + y * stride + x;
        vec2 v = vec2(guide[j+1] - guide[j-1], guide[j+stride] - guide[j-stride]);
        tensor += v.xxy * v.xyy;
#ifdef TCA_ALIAS
        curvature += sq(guide[j] - low(j));
#endif
    }
#endif
    float trace = tensor.x + tensor.z;
    vec2 steer = vec2(tensor.x - tensor.z, 2.0 * tensor.y) / (trace + .001);
    float detail = trace / (trace + .08);
    float range2 = .0006 + .12 * trace + 2.0 * sq(g - ref);
    float falloff = mix(.85, .20, detail);
    vec2 mass = vec2(0.0), diff = vec2(0.0);
    vec2 nearMass = vec2(0.0), nearDiff = vec2(0.0), energy = vec2(0.0);
#ifdef TCA_COLOR
    vec2 nearColor = vec2(0.0), color = vec2(0.0), color2 = vec2(0.0);
#endif
#ifdef TCA_PHASE
    // A is the color of the R/B samples on this row, B the other one.
    Accum a = zeroAccum, b = zeroAccum;
    if (atGreen) {
        PAIR(a,1,0); PAIR(a,3,0);
        PAIR(a,1,2); PAIR(a,-1,2); PAIR(a,3,2); PAIR(a,-3,2);
        PAIR(b,0,1); PAIR(b,0,3);
        PAIR(b,2,1); PAIR(b,-2,1); PAIR(b,2,3); PAIR(b,-2,3);
        support = vec2(12.0);
    } else {
        PAIR(a,2,0); PAIR(a,0,2); PAIR(a,2,2); PAIR(a,-2,2);
        PAIR(b,1,1); PAIR(b,-1,1); PAIR(b,3,1); PAIR(b,-3,1);
        PAIR(b,1,3); PAIR(b,-1,3); PAIR(b,3,3); PAIR(b,-3,3);
        support = (p.y & 1) == 0 ? vec2(8,16) : vec2(16,8);
    }
    mass = RB(mass); diff = RB(d); energy = RB(dd);
    color = RB(c); color2 = RB(cc); broad = RB(broad); cubic = RB(cubic);
    nearMass = vec2(atGreen ? 2.0 : 4.0);
    nearDiff = RB(nearD); nearColor = RB(nearC);
#else
    for (int y = -radius; y <= radius; ++y) {
        // Visit only R/B sites. Leave the center out of its own predictor.
        int first = -radius + int(isG(p.y + y, p.x - radius));
        for (int x = first; x <= radius; x += 2) {
            if (x == 0 && y == 0) continue;
            int j = center + y * stride + x;
            float across = dot(steer, vec2(x*x-y*y, 2*x*y));
            float spatial = exp2(-falloff * (float(x*x + y*y) + .55 * across));
            // Both the local intensity and a less aliased neighborhood must
            // support transport. A small floor covers isolated highlights.
            float a = range2 / (range2 + sq(guide[j] - g));
            float b = range2 / (range2 + sq(low(j) - ref));
            float w = spatial * (.05 + .95 * a * b);
            int k = FC(p.y + y, p.x + x) / 2;
            mass[k] += w;
            float d = encode(cfa[j]) - guide[j];
            diff[k] += w * d;
            energy[k] += w * d * d;
#ifdef TCA_ALIAS
            cubic[k] += cubicWeight(x) * cubicWeight(y) * d;
            broad[k] += d;
            support[k] += 1.0;
#endif
#ifdef TCA_COLOR
            float c = encode(cfa[j]);
            color[k] += w * c;
            color2[k] += w * c * c;
#endif
            if (x*x + y*y <= 4) {
                nearMass[k] += 1.0;
                nearDiff[k] += d;
#ifdef TCA_COLOR
                nearColor[k] += c;
#endif
            }
        }
    }
#endif
    diff /= mass;
    // High residual variance relative to green detail suggests a color
    // boundary. Fall back toward symmetric nearest sites per color. For
    // every RGGB phase the radius-2 disk contains both R and B off-center.
    vec2 variance = max(energy / mass - diff * diff, vec2(0.0));
    vec2 risk = variance / (variance + .00010 + .018 * range2);
#ifdef TCA_ALIAS
    broad /= support;
    float coherence = length(steer);
    float rough = curvature / (curvature + .012 * trace + .0008);
    // A coherent edge with large mean or varying chroma favors a narrow
    // predictor. Curvature without a stable hue or orientation favors a
    // wider one. This is a soft decision, not a frequency cutoff.
    float edge = smoothstep(.075, .25, length(broad) + 1.2 * sqrt(variance.x + variance.y))
               * smoothstep(.20, .76, coherence);
    float alias = min(1.0, 1.25 * rough) * (1.0 - smoothstep(.045, .21, length(broad)))
                * (1.0 - smoothstep(.4, .94, coherence));
    diff = mix(diff, nearDiff / nearMass, (.8 + .2 * edge) * risk);
#else
    diff = mix(diff, nearDiff / nearMass, .8 * risk);
#endif
#ifdef TCA_COLOR
    // If R (or B) is nearly constant while its difference from G is
    // textured, adding G back can print false detail onto a color plateau.
    // Prefer direct interpolation only when its local variance is much
    // smaller, and largely suppress this fallback near neutral colors.
    nearColor /= nearMass;
    color /= mass;
    vec2 colorVar = max(color2 / mass - color * color, vec2(0.0));
    vec2 fallback = variance / (variance + 4.0 * colorVar + .0001);
    fallback *= .15 + .85 * smoothstep(vec2(.025), vec2(.22), abs(diff));
#endif
#ifdef TCA_ALIAS
    // The center is excluded: a cubic estimate exists only for missing colors.
    if (channel != 1) cubic[channel / 2] = diff[channel / 2];
    diff = mix(diff, cubic, .75 * edge * risk);
    // In rough, weakly colored patches the nearest residuals are often
    // aliasing. Use a phase-balanced mean without a green similarity bias.
#ifdef TCA4PYR
    // Do not average away saturated shadow detail when read noise is low.
    float saturated = smoothstep(.015,.06,dot(broad,broad)/(ref*ref+.002));
    alias *= 1.-.65*saturated*(1.-smoothstep(.18,.35,ref))*(1.-smoothstep(.001,.004,tile.rootToe));
    // At high read noise, suppress uncorrelated residuals away from edges.
    float noisy = smoothstep(.001,.003,tile.rootToe)*(1.-edge);
    alias = max(alias,.22*noisy*(1.-smoothstep(.001,.005,variance.x+variance.y)));
#endif
    diff = mix(diff, broad, alias);
    fallback *= 1.0 - alias;
#endif
    // At an R/B site use the measured color to correct the provisional
    // green, limiting feedback when the same-color neighbors disagree.
    if (channel != 1) {
        float delta = encode(cfa[center]) - diff[channel / 2] - g;
        float trust = mix(.45, .92, detail) * (1.0 - .7 * risk[channel / 2]);
#ifdef TCA_COLOR
        trust *= 1.0 - .8 * fallback[channel / 2];
#endif
#ifdef TCA_ALIAS
        // On a color boundary a residual may be real color, not a green
        // error. On weakly colored fine texture it can recover luma detail.
        trust = mix(trust * (1.0 - edge), 1.0, alias);
#ifdef TCA_PHASE
        // A thin colored edge can contaminate green on BOTH R and B sites.
        // Require variation in the color itself and its difference from G.
        // If both channels vary together, preserve the original texture.
        float scatter = colorVar[channel / 2];
        trust *= 1.0 - smoothstep(.35, .80, scatter / (scatter + .17 * trace + .00012));
        vec2 chromaPower = min(variance, colorVar);
        float peak = max(chromaPower.x, chromaPower.y);
        float floorPower = min(chromaPower.x, chromaPower.y);
        float guard = smoothstep(.22, .55, peak / (peak + .05 * trace + 1.7 * floorPower + .00010));
        // Test the next ring of *measured* G, not the possibly aliased
        // center guide. High-frequency luma can be flat on the inner cross.
        vec4 wingA = vec4(guide[center-2-stride], guide[center+2+stride],
                          guide[center-2+stride], guide[center+2-stride]);
        vec4 wingB = vec4(guide[center-1-2*stride], guide[center+1+2*stride],
                          guide[center-1+2*stride], guide[center+1-2*stride]);
        float meanG = dot(wingA + wingB, vec4(.125));
        wingA -= meanG; wingB -= meanG;
        float spread = dot(wingA, wingA) + dot(wingB, wingB);
        guard *= 1.0 - smoothstep(.025, .15, spread);
        guard *= smoothstep(.16, .43, peak / (peak + .32 * spread + .00012));
        trust *= 1.0 - guard;
#endif
        g += trust * delta * mix(range2 / (range2 + sq(delta)), 1.0, alias);
#ifdef TCA_PHASE
        // Only constrain extrapolation. The four axial neighbors of R/B
        // are measured green samples, not other reconstructed values.
        vec2 boundsA = vec2(guide[center-1], guide[center-stride]);
        vec2 boundsB = vec2(guide[center+1], guide[center+stride]);
        vec2 lo = min(boundsA, boundsB), hi = max(boundsA, boundsB);
        float bound = clamp(g, min(lo.x,lo.y), max(hi.x,hi.y));
        g = mix(g, bound, guard);
#endif
#else
        g += trust * delta * range2 / (range2 + sq(delta));
#endif
    }
#ifdef TCA_COLOR
    // Blend in the square-root domain. No hard upper bound on highlights.
    diff = mix(diff, nearColor - g, fallback);
#endif
#ifdef TCA_PHASE
    // On a colored edge the adaptive predictor can give each Bayer phase
    // a different blur width. Reuse the separable cubic midpoint on both
    // axes. Share confidence across R/B only where green is smooth.
    vec2 activity = min(variance, colorVar);
    vec2 match = smoothstep(vec2(.12), vec2(.48), activity / (activity + .065 * trace + .00005));
    match = max(match, match.yx * (1.0 - smoothstep(.006, .04, trace)));
    // Preserve the alias fallback and limit cubic overshoot near impulses.
    float fine = smoothstep(.06, .32, trace + 4.0 * curvature);
    vec2 shift = cubic - diff;
    diff += shift * match * (1.0 - max(.7 * alias, fine)) * (.020 / (.020 + shift * shift));
#endif
    vec3 rgb = vec3(decode(g + diff.r), decode(g), decode(g + diff.g));
#ifdef TCA4PYR
    rgb[channel] = cfa[center];
#else
    rgb[channel] = max(0.0, cfa[center]);
#endif
#ifdef TCA4PYR
    rgb = localRepair(rgb, ivec2(col,row), center, channel, atGreen, broad, RB(residualPower)/support);
#elif defined(TCA_PHASE)
    // At a white highlight boundary R and B can straddle a subpixel step.
    // Check both sides on the CFA, within the four-pixel shared halo.
    if (trace > .1 && max(max(rgb.x, rgb.z), rgb.y) > .31) {
        int axis = tensor.x > tensor.z ? 1 : stride;
        int across = axis == 1 ? stride : 1;
        int dir = guide[center + 2*axis] > guide[center - 2*axis] ? axis : -axis;
        int hi = center + 3*dir, lo = center - 2*dir;
        vec4 high = vec4(cfa[hi], cfa[hi+dir], cfa[hi+across], cfa[hi+dir+across]);
        vec4 lowSide = vec4(cfa[lo], cfa[lo-dir], cfa[lo+across], cfa[lo-dir+across]);
        float highMin = min(min(high.x, high.y), min(high.z, high.w));
        float highMax = max(max(high.x, high.y), max(high.z, high.w));
        float lowMin = min(min(lowSide.x, lowSide.y), min(lowSide.z, lowSide.w));
        float lowMax = max(max(lowSide.x, lowSide.y), max(lowSide.z, lowSide.w));
        float weight = smoothstep(1.12, 1.52, highMin)
                     * (1. - smoothstep(.15, .30, (highMax-highMin) / max(highMax, .01)));
        weight *= 1. - smoothstep(.24, .52, (lowMax-lowMin) / max(lowMax, .04));
        weight *= 1. - smoothstep(.43, .82, lowMax / max(highMin, .01));

        // The dim-side quad starts two steps away, on the center's phase.
        // Fade its R-G and B-G offsets toward the core, preserving green.
        int orthogonal = axis == 1 ? FC(p.y+1, p.x) : FC(p.y, p.x+1);
        vec2 darkRB = atGreen ? lowSide.zy : lowSide.xw;
        if ((atGreen ? orthogonal : channel) == 2) darkRB = darkRB.yx;
        float darkG = .5 * (atGreen ? lowSide.x+lowSide.w : lowSide.y+lowSide.z);
        vec2 residual = clamp(darkRB - darkG, vec2(-.07), vec2(.07));
        float core = smoothstep(darkG, max(highMin, darkG+.001), rgb.y);
        vec2 model = (1. - core) * residual;
        vec2 error = rgb.xz - rgb.y - model;
        vec2 allow = .012 + vec2(.025 * rgb.y);
        vec2 target = rgb.y + model + clamp(error, -allow, allow);
        rgb.xz = mix(rgb.xz, max(target, vec2(0.)), weight);
    }
#endif
    imageStore(img_out, o + u_outoff, vec4(rgb, 1.0));
}
