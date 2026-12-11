//
// Created by eszdman on 20.11.2026.
//

#include "workgroup.glsl"

#include "merge_inputs.glsl"

#define supportInitialized (frameIndex > 1u)
ivec2 outputSize() { return rawHalf + cfaShift; }
bool outsideQuad(ivec2 p) { return any(lessThan(p,ivec2(0))) || any(greaterThanEqual(p,outputSize())); }
// The shared combine kernels use zero extension for halo taps.
vec4 readBase(ivec2 p) { return outsideQuad(p) ? vec4(0) : imageLoad(Base,p); }
vec4 readAligned(ivec2 p) { return outsideQuad(p) ? vec4(0) : imageLoad(Aligned,p); }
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
vec4 kernelTexel(ivec2 p) { return imageLoad(KernelMap,clamp(p,ivec2(0),kernelSize-1)); }
// Match texture(kernelsMap, p / (2 * kernelSize)) with LINEAR and CLAMP_TO_EDGE.
vec4 sampleKernel(vec2 uv) {
    vec2 pos = uv*vec2(kernelSize) - 0.5;
    ivec2 i = ivec2(floor(pos));
    vec2 f = fract(pos);
    return mix(mix(kernelTexel(i), kernelTexel(i+ivec2(1,0)), f.x),
               mix(kernelTexel(i+ivec2(0,1)), kernelTexel(i+1), f.x), f.y);
}
#if CFA_COVERAGE
vec4 readMass(ivec2 p) { return imageLoad(AlignedCoverage,p); }
vec4 readLaneSupport(ivec2 p) { return imageLoad(LaneSupport,p); }
void writeLaneSupport(ivec2 p, vec4 v) { imageStore(LaneSupport,p,v); }
#endif
#define ESD4D_VULKAN 1
#define inTexture readBase
#define diffTexture readAligned
#define outTexture writeMerged
#define imageLoad(resource,p) resource(p)
#define imageStore(resource,p,v) resource(p,v)
#define imageSize(resource) outputSize()
#define textureSize(resource,lod) kernelSize
#define texture(resource,uv) sampleKernel(uv)
