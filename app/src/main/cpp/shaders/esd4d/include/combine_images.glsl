//
// Created by eszdman on 20.11.2026.
//

#include "workgroup.glsl"

#include "merge_inputs.glsl"
#include "warp_validity.glsl"

#define supportInitialized (frameIndex > 1u)
ivec2 outputSize() { return rawHalf + cfaShift; }
bool outsideQuad(ivec2 p) { return any(lessThan(p,ivec2(0))) || any(greaterThanEqual(p,outputSize())); }
// Combine kernels use zero extension for halo taps.
vec4 readBase(ivec2 p) { return outsideQuad(p) ? vec4(0) : texelFetch(Base,p,0); }
vec4 readAligned(ivec2 p) { return outsideQuad(p) ? vec4(0) : texelFetch(Aligned,p,0); }
vec4 supportTexture(ivec2 p) { return imageLoad(Support,p); }
void supportTexture(ivec2 p, vec4 v) {
    if (squaredSupportEnabled != 0u) {
        float weight = v.x - (supportInitialized ? imageLoad(Support,p).x : 1.);
        float prior = supportInitialized ? imageLoad(SquaredSupport,p).x : 1.;
        imageStore(SquaredSupport,p,vec4(prior + weight * weight));
    }
    imageStore(Support,p,v);
}
void writeMerged(ivec2 p, vec4 v) { imageStore(Output,p,v); }
// Support is in-place; only the first alternate must seed the reference.
bool skipMissingWarp(ivec2 p) {
#if !CFA_COVERAGE
    if (unavailable(texelFetch(Aligned,p,0))) {
        if (!supportInitialized) supportTexture(p,vec4(1));
        writeMerged(p,readBase(p));
        return true;
    }
#endif
    return false;
}
vec4 kernelTexel(ivec2 p) { return texelFetch(KernelMap,clamp(p,ivec2(0),kernelSize-1),0); }
// Explicit bilinear sampling with clamp-to-edge.
vec4 sampleKernel(vec2 uv) {
    vec2 pos = uv*vec2(kernelSize) - 0.5;
    ivec2 i = ivec2(floor(pos));
    vec2 f = fract(pos);
    return mix(mix(kernelTexel(i), kernelTexel(i+ivec2(1,0)), f.x),
               mix(kernelTexel(i+ivec2(0,1)), kernelTexel(i+1), f.x), f.y);
}
#if CFA_COVERAGE
vec4 readMass(ivec2 p) { return texelFetch(AlignedCoverage,p,0); }
vec4 readLaneSupport(ivec2 p) { return imageLoad(LaneSupport,p); }
void writeLaneSupport(ivec2 p, vec4 v) { imageStore(LaneSupport,p,v); }
#endif
