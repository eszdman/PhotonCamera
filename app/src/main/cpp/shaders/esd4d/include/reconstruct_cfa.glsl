// Share the exact alignment field evaluation with warp.comp. Gyro projection
// is composed below at each individual CFA site, not at the quad center.
#define ESD4D_VULKAN 1
#define ESD4D_MOTION_ONLY 1
#define alignmentTexture Motion
#define texelFetch(resource,p,lod) imageLoad(resource,p)
#if FLOW
#define baseTexture Base
#define textureSize(resource,lod) imageSize(resource)
#include "merge/mergeAlignFlow.glsl"
#else
#define TILE_AL tileSize
#define M_PI 3.14159265358979323846
const ivec2 shift = ivec2(0);
#include "merge/mergeAlign.glsl"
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
// Away from boundaries, the red and blue sites share a displacement and
// weights. The greens share a second lattice, swapping phases on odd steps.
// Evaluate the four lanes together, including for the proxy-only halo.
vec4 gatherInterior(ivec2 p, vec2 motion, vec4 running, vec2 axis, vec2 precisionK,
                    bool reconstruct, out vec4 mass, out vec4 delta) {
    vec2 green = vec2(motion.x+motion.y,motion.x-motion.y);
    ivec2 rb = p + ivec2(floor(motion)), g = ivec2(floor(green));
    vec4 proxy = vec4(0), norm = vec4(0);
    mass = delta = vec4(0);
    for (int j=0; j<4; ++j) {
        ivec2 corner = ivec2(j&1,j>>1);
        ivec2 q = g+corner;
        ivec2 stepRaw = ivec2(q.x+q.y,q.x-q.y);
        ivec2 at = p+(stepRaw >> 1);
        vec4 source;
        source.xw = imageLoad(Source,rb+corner).xw;
        if ((stepRaw.x&1)==0) source.yz = imageLoad(Source,at).yz;
        else source.yz = vec2(imageLoad(Source,at+ivec2(1,0)).z, imageLoad(Source,at+ivec2(0,1)).y);
        vec2 r = vec2(corner)-fract(motion), s = vec2(corner)-fract(green);
        vec2 b = 1.-abs(r), c = 1.-abs(s);
        vec4 bilinear = vec2(b.x*b.y,c.x*c.y).xyyx;
        proxy += bilinear*source;
        norm += bilinear;
        if (reconstruct) {
            vec4 w = vec2(siteWeight(r,false,axis,precisionK),siteWeight(s,true,axis,precisionK)).xyyx;
            if (exposure<.95) w *= step(source,vec4(.80));
            mass += w;
            delta += w*(min(source*exposure,vec4(1))-running);
        }
    }
    return clamp(clamp(proxy/norm,0.,1.)*exposure,0.,1.);
}
#endif

// The return value is only a motion proxy. Never normalize the sufficient
// statistics within an alternate. Halo invocations skip the kernel entirely.
vec4 gatherCfa(ivec2 p, vec4 running, vec2 axis, vec2 confidence, bool reconstruct,
               out vec4 mass, out vec4 delta) {
#if FLOW
    vec2 motion = guidedMotion(p, rawHalf+cfaShift, running);
#else
    vec2 motion = tileMotion(p);
#endif
    vec4 proxy = running/exposure;
    mass = delta = vec4(0);
    // Isotropic in flats and junctions. Gradually narrow across coherent
    // contours, without suddenly changing the footprint at a threshold.
    float isotropic = mix(.52,.19,confidence.y);
    float steering = smoothstep(0.,.8,confidence.x);
    vec2 sigma = mix(vec2(isotropic),vec2(.40,.15),steering);
    vec2 precisionK = .5/(sigma*sigma);
    if (reconstruct) axis = normalize(axis);
#if !CFA_PROJECT_GYRO
    // Leave one lattice step on both sides for the quincunx footprint.
    vec2 raw = 2.*(vec2(p)+motion)-vec2(cfaShift);
    if (all(greaterThanEqual(p,cfaShift)) && all(lessThan(p,rawHalf)) &&
        all(greaterThanEqual(raw,vec2(2))) && all(lessThanEqual(raw,vec2(2*rawHalf-4))))
        return gatherInterior(p,motion,running,axis,precisionK,reconstruct,mass,delta);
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
        // Lattice axes: (2,0),(0,2) or (1,1),(1,-1). Work relative to
        // the target, so a zero displacement selects its own green phase.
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
            if (!reconstruct || (exposure<.95 && source>.80)) continue;
            float w = siteWeight(r,green,axis,precisionK);
            mass[lane] += w;
            delta[lane] += w*(min(source*exposure,1.)-running[lane]);
        }
        if (validMass>0.) proxy[lane] = agreement/validMass;
    }
    return clamp(clamp(proxy,0.,1.)*exposure,0.,1.);
}
