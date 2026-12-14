// Share the exact alignment field evaluation with warp.comp. Gyro projection
// is composed below at each individual CFA site, not at the quad center.
#define ESD4D_VULKAN 1
#define ESD4D_MOTION_ONLY 1
#define alignmentTexture Motion
#ifdef RAPID_SAMPLED
#define imageLoad(resource,p) texelFetch(resource,p,0)
#define imageSize(resource) textureSize(resource,0)
#else
#define texelFetch(resource,p,lod) imageLoad(resource,p)
#endif
#if FLOW
#define baseTexture Base
#ifndef RAPID_SAMPLED
#define textureSize(resource,lod) imageSize(resource)
#endif
#include "merge/mergeAlignFlow.glsl"
#else
#define TILE_AL tileSize
#define M_PI 3.14159265358979323846
const ivec2 shift = ivec2(0);
#include "merge/mergeAlign.glsl"
vec2 fastTileMotion(ivec2 xy) {
    vec2 grid = (2.0*vec2(xy) - vec2(cfaShift) + 1.0) / float(TILE_AL) - 1.0;
    ivec2 cell = ivec2(floor(grid));
    vec2 fraction = fract(grid);
    ivec2 maxCell = alignmentSize - 1;
    ivec2 c0 = clamp(cell, ivec2(0), maxCell);
    ivec2 c1 = clamp(cell + ivec2(1), ivec2(0), maxCell);
    vec2 m00 = vec4ToAlignment(imageLoad(Motion, c0));
    vec2 m10 = vec4ToAlignment(imageLoad(Motion, ivec2(c1.x, c0.y)));
    vec2 m01 = vec4ToAlignment(imageLoad(Motion, ivec2(c0.x, c1.y)));
    vec2 m11 = vec4ToAlignment(imageLoad(Motion, c1));
    return mix(mix(m00, m10, fraction.x), mix(m01, m11, fraction.x), fraction.y);
}
#endif

float siteWeight(vec2 r, bool green, vec2 axis, vec2 precisionK) {
    // Rotate lattice offsets back into the camera axes for the tangent dot.
    vec2 d = green ? vec2(r.x+r.y,r.x-r.y)*.70710678 : r;
    float u = dot(d,axis), v = dot(d,vec2(-axis.y,axis.x));
    float cost = precisionK.x*u*u+precisionK.y*v*v;
    // A lattice-aligned alternate contributes exactly one original sample.
    vec2 taper = smoothstep(vec2(0),vec2(.35),1.-abs(r));
    return taper.x*taper.y*exp(-cost);
}

#if !CFA_PROJECT_GYRO
// The 2x2 R/B quad footprint already contains 3 of the 4 quads needed by the
// rotated green quincunx lattice; only one extra quad fetch is required.
void selectInteriorGreens(ivec2 dg, vec4 q00, vec4 q10, vec4 q01, vec4 q11, vec4 qe,
                          out vec2 g00, out vec2 g10, out vec2 g01, out vec2 g11) {
    if (dg.x==0) {
        if (dg.y==0) {
            g00 = q00.yz; g10 = vec2(q10.z,q01.y); g01 = vec2(qe.z,q00.y); g11 = q10.yz;
        } else {
            g00 = vec2(q00.z,qe.y); g10 = q01.yz; g01 = q00.yz; g11 = vec2(q10.z,q01.y);
        }
    } else {
        if (dg.y==0) {
            g00 = vec2(q10.z,q01.y); g10 = q11.yz; g01 = q10.yz; g11 = vec2(qe.z,q11.y);
        } else {
            g00 = q01.yz; g10 = vec2(q11.z,qe.y); g01 = vec2(q10.z,q01.y); g11 = q11.yz;
        }
    }
}

void loadInteriorCorners(ivec2 p, vec2 motion, out vec2 fm, out vec2 fg,
                         out vec4 s00, out vec4 s10, out vec4 s01, out vec4 s11) {
    vec2 green = vec2(motion.x+motion.y, motion.x-motion.y);
    ivec2 m0 = ivec2(floor(motion)), g = ivec2(floor(green));
    ivec2 rb = p + m0;
    fm = fract(motion);
    fg = fract(green);
    ivec2 dg = g - ivec2(m0.x+m0.y, m0.x-m0.y);
    if (dg.x>=0 && dg.x<=1 && dg.y>=-1 && dg.y<=0) {
        vec4 q00 = imageLoad(Source, rb);
        vec4 q10 = imageLoad(Source, rb + ivec2(1,0));
        vec4 q01 = imageLoad(Source, rb + ivec2(0,1));
        vec4 q11 = imageLoad(Source, rb + ivec2(1,1));
        ivec2 extraOff = dg.x==0
            ? (dg.y==0 ? ivec2(1,-1) : ivec2(-1,1))
            : (dg.y==0 ? ivec2(2,0)  : ivec2(0,2));
        vec4 qe = imageLoad(Source, rb + extraOff);
        vec2 g00, g10, g01, g11;
        selectInteriorGreens(dg, q00, q10, q01, q11, qe, g00, g10, g01, g11);
        s00 = vec4(q00.x, g00, q00.w);
        s10 = vec4(q10.x, g10, q10.w);
        s01 = vec4(q01.x, g01, q01.w);
        s11 = vec4(q11.x, g11, q11.w);
        return;
    }
    // Exact fallback for rare FP32 rounding boundary cases where dg leaves {0,1}x{-1,0}.
    vec4 s[4];
    for (int j=0; j<4; ++j) {
        ivec2 corner = ivec2(j&1, j>>1);
        ivec2 q = g + corner;
        ivec2 stepRaw = ivec2(q.x+q.y, q.x-q.y);
        ivec2 at = p + (stepRaw >> 1);
        vec4 source;
        source.xw = imageLoad(Source, rb+corner).xw;
        if ((stepRaw.x&1)==0) source.yz = imageLoad(Source, at).yz;
        else source.yz = vec2(imageLoad(Source, at+ivec2(1,0)).z, imageLoad(Source, at+ivec2(0,1)).y);
        s[j] = source;
    }
    s00 = s[0]; s10 = s[1]; s01 = s[2]; s11 = s[3];
}

vec4 gatherInteriorProxy(ivec2 p, vec2 motion) {
    vec2 fm, fg;
    vec4 s00, s10, s01, s11;
    loadInteriorCorners(p, motion, fm, fg, s00, s10, s01, s11);
    vec4 proxy = vec4(0), norm = vec4(0);
    for (int j=0; j<4; ++j) {
        ivec2 corner = ivec2(j&1, j>>1);
        vec4 source = j==0 ? s00 : (j==1 ? s10 : (j==2 ? s01 : s11));
        vec2 r = vec2(corner)-fm, s = vec2(corner)-fg;
        vec2 b = 1.-abs(r), c = 1.-abs(s);
        vec4 bilinear = vec2(b.x*b.y, c.x*c.y).xyyx;
        proxy += bilinear*source;
        norm += bilinear;
    }
    return clamp(clamp(proxy/norm, 0., 1.)*exposure, 0., 1.);
}

void gatherInteriorReconstruction(ivec2 p, vec2 motion, vec4 running, vec2 axis, vec2 precisionK,
                                  out vec4 mass, out vec4 delta) {
    vec2 fm, fg;
    vec4 s00, s10, s01, s11;
    loadInteriorCorners(p, motion, fm, fg, s00, s10, s01, s11);
    mass = delta = vec4(0);
    for (int j=0; j<4; ++j) {
        ivec2 corner = ivec2(j&1, j>>1);
        vec4 source = j==0 ? s00 : (j==1 ? s10 : (j==2 ? s01 : s11));
        vec2 r = vec2(corner)-fm, s = vec2(corner)-fg;
        vec4 w = vec2(siteWeight(r,false,axis,precisionK), siteWeight(s,true,axis,precisionK)).xyyx;
        if (exposure<.95) w *= step(source, vec4(.80));
        mass += w;
        delta += w*(min(source*exposure, vec4(1))-running);
    }
}
#endif

// Proxy-only path for rapid_proxy.comp.
vec4 gatherProxyWithMotion(ivec2 p, vec2 motion) {
#if !CFA_PROJECT_GYRO
    vec2 raw = 2.*(vec2(p)+motion)-vec2(cfaShift);
    if (all(greaterThanEqual(p,cfaShift)) && all(lessThan(p,rawHalf)) &&
        all(greaterThanEqual(raw,vec2(2))) && all(lessThanEqual(raw,vec2(2*rawHalf-4))))
        return gatherInteriorProxy(p, motion);
#endif
    vec4 running = imageLoad(Base, p);
    vec4 proxy = running/exposure;
    for (int lane=0; lane<4; ++lane) {
        ivec2 target = 2*p + ivec2(lane&1,lane>>1);
        ivec2 raw = target-cfaShift;
        if (any(lessThan(raw,ivec2(0))) || any(greaterThanEqual(raw,2*rawHalf))) continue;
        vec2 shiftRaw = 2.*motion;
#if CFA_PROJECT_GYRO
        vec3 h = gyroHomography*vec3(vec2(raw)+shiftRaw,1.);
        if (abs(h.z)<1.e-8) continue;
        shiftRaw = h.xy/h.z-vec2(raw);
#endif
        vec2 center = vec2(raw)+shiftRaw;
        if (!all(greaterThanEqual(center,vec2(0))) || !all(lessThanEqual(center,vec2(2*rawHalf-1)))) continue;
        bool green = lane==1 || lane==2;
        vec2 loc = .5*(green ? vec2(shiftRaw.x+shiftRaw.y,shiftRaw.x-shiftRaw.y) : shiftRaw);
        ivec2 lo = ivec2(floor(loc));
        vec2 f = fract(loc);
        float agreement = 0., validMass = 0.;
        for (int j=0; j<4; ++j) {
            ivec2 corner = ivec2(j&1,j>>1);
            ivec2 q = lo+corner;
            ivec2 site = target + (green ? ivec2(q.x+q.y,q.x-q.y) : 2*q);
            if (any(lessThan(site,cfaShift)) || any(greaterThanEqual(site,cfaShift+2*rawHalf))) continue;
            int phase = (site.x&1)+2*(site.y&1);
            float source = imageLoad(Source,site/2)[phase];
            vec2 r = vec2(corner)-f;
            vec2 b = 1.-abs(r);
            agreement += b.x*b.y*source;
            validMass += b.x*b.y;
        }
        if (validMass>0.) proxy[lane] = agreement/validMass;
    }
    return clamp(clamp(proxy,0.,1.)*exposure,0.,1.);
}

vec4 gatherProxy(ivec2 p) {
#if FLOW
    vec4 running = imageLoad(Base, p);
    vec2 motion = guidedMotion(p, rawHalf+cfaShift, running);
#else
    vec2 motion = fastTileMotion(p);
#endif
    return gatherProxyWithMotion(p, motion);
}

// Reconstruction-only path for rapid_merge.comp.
void gatherReconstruction(ivec2 p, vec4 running, vec2 axis, vec2 confidence,
                          out vec4 mass, out vec4 delta) {
#if FLOW
    vec2 motion = guidedMotion(p, rawHalf+cfaShift, running);
#else
    vec2 motion = fastTileMotion(p);
#endif
    mass = delta = vec4(0);
    float isotropic = mix(.52,.19,confidence.y);
    float steering = smoothstep(0.,.8,confidence.x);
    vec2 sigma = mix(vec2(isotropic),vec2(.40,.15),steering);
    vec2 precisionK = .5/(sigma*sigma);
    axis = normalize(axis);
#if !CFA_PROJECT_GYRO
    vec2 raw = 2.*(vec2(p)+motion)-vec2(cfaShift);
    if (all(greaterThanEqual(p,cfaShift)) && all(lessThan(p,rawHalf)) &&
        all(greaterThanEqual(raw,vec2(2))) && all(lessThanEqual(raw,vec2(2*rawHalf-4)))) {
        gatherInteriorReconstruction(p, motion, running, axis, precisionK, mass, delta);
        return;
    }
#endif
    for (int lane=0; lane<4; ++lane) {
        ivec2 target = 2*p + ivec2(lane&1,lane>>1);
        ivec2 raw = target-cfaShift;
        if (any(lessThan(raw,ivec2(0))) || any(greaterThanEqual(raw,2*rawHalf))) continue;
        vec2 shiftRaw = 2.*motion;
#if CFA_PROJECT_GYRO
        vec3 h = gyroHomography*vec3(vec2(raw)+shiftRaw,1.);
        if (abs(h.z)<1.e-8) continue;
        shiftRaw = h.xy/h.z-vec2(raw);
#endif
        vec2 center = vec2(raw)+shiftRaw;
        if (!all(greaterThanEqual(center,vec2(0))) || !all(lessThanEqual(center,vec2(2*rawHalf-1)))) continue;
        bool green = lane==1 || lane==2;
        vec2 loc = .5*(green ? vec2(shiftRaw.x+shiftRaw.y,shiftRaw.x-shiftRaw.y) : shiftRaw);
        ivec2 lo = ivec2(floor(loc));
        vec2 f = fract(loc);
        for (int j=0; j<4; ++j) {
            ivec2 corner = ivec2(j&1,j>>1);
            ivec2 q = lo+corner;
            ivec2 site = target + (green ? ivec2(q.x+q.y,q.x-q.y) : 2*q);
            if (any(lessThan(site,cfaShift)) || any(greaterThanEqual(site,cfaShift+2*rawHalf))) continue;
            int phase = (site.x&1)+2*(site.y&1);
            float source = imageLoad(Source,site/2)[phase];
            if (exposure<.95 && source>.80) continue;
            vec2 r = vec2(corner)-f;
            float w = siteWeight(r,green,axis,precisionK);
            mass[lane] += w;
            delta[lane] += w*(min(source*exposure,1.)-running[lane]);
        }
    }
}

#ifdef RAPID_SAMPLED
#undef imageLoad
#undef imageSize
#endif