#include <utils/import_amaze.glsl>
uniform sampler2D u_axes;
#include <utils/import_amaze_mirror.glsl>
layout(binding = 0, rgba16f) writeonly uniform image2D img_out;
vec2 cost(ivec2 p) { return texelFetch(u_axes, p, 0).zw; }
#ifdef TCA4PYR
// Two components per 2x2 block, in gather order: SW, SE, NE, NW.
struct Costs { vec2 sw, se, ne, nw; };
Costs gatherCosts(ivec2 corner) {
    // Aim at the corner shared by four texels, not a footprint boundary.
    vec2 uv=vec2(corner)/vec2(textureSize(u_axes,0));
    vec4 h=textureGather(u_axes,uv,2), v=textureGather(u_axes,uv,3);
    return Costs(vec2(h.x,v.x),vec2(h.y,v.y),vec2(h.z,v.z),vec2(h.w,v.w));
}
// Aligned sensor pairs occupy either RG or BA of a single texel.
vec2 readPair(sampler2D packedCfa,ivec2 p) {
    vec4 v=texelFetch(packedCfa,ivec2(p.x>>2,p.y),0);
    return (p.x&2)==0 ? v.xy : v.zw;
}
#endif
float estimateGreen(ivec2 s) {
    vec4 a = texelFetch(u_axes, s, 0);
    vec2 c = 4.0 * a.zw + .002;
#ifdef TCA4PYR
    // Four disjoint blocks cover sixteen neighbors. Keep the other four
    // as direct loads and preserve accumulation order for FP16 rounding.
    Costs t=gatherCosts(s+ivec2(0,-1)), r=gatherCosts(s+ivec2(2,0));
    Costs b=gatherCosts(s+ivec2(1,2)), l=gatherCosts(s+ivec2(-1,1));
    c += 2.0*(l.ne+t.se);
    c += l.se+t.sw;
    c += .75*(t.nw+cost(s+ivec2(-2,-1)));
    c += .75*(cost(s+ivec2(-1,2))+l.sw);
    c += l.nw+t.ne;
    c += 2.0*(r.sw+b.nw);
    c += b.ne+r.nw;
    c += .75*(cost(s+ivec2(1,-2))+r.ne);
    c += .75*(b.se+cost(s+ivec2(2,1)));
    c += r.se+b.sw;
#else
    for (int i=-1; i<=1; i+=2) {
        c += 2.0 * (cost(s + ivec2(i,0)) + cost(s + ivec2(0,i)));
        c += cost(s+ivec2(i,1)) + cost(s+ivec2(i,-1));
        for (int j=-1; j<=1; j+=2)
            c += .75 * (cost(s + ivec2(i,2*j)) + cost(s + ivec2(2*i,j)));
        c += cost(s + ivec2(2*i,0)) + cost(s + ivec2(0,2*i));
    }
#endif
    // Inverse-cubic direction confidence. Cross-multiply to avoid
    // inverting small residuals; keep the accumulator in float32.
    c = c * c * c;
#ifdef TCA4PYR
    return decode(dot(c.yx, a.xy) / (c.x + c.y));
#else
    float e = max(dot(c.yx, a.xy) / (c.x + c.y), .02);
    return e*e - .0004;
#endif
}

void main() {
    ivec2 dst = ivec2(gl_GlobalInvocationID.xy);
    ivec2 p = dst * ivec2(2, 1);
    if (any(greaterThanEqual(p, u_size))) return;
    int phase = p.y & 1;
    ivec2 s = p + ivec2(phase, 0), t = p + ivec2(1 - phase, 0);
#ifdef TCA4PYR
    ivec2 src=p+u_off;
    float g,raw;
    if ((src.x&1)==0 && src.x>=0 && src.x+1<u_insize.x) {
        src.y=mirroredCfa(p,u_off,u_insize).y;
        vec2 samples=readPair(u_cfa,src);
        raw=samples[phase]; g=samples[1-phase];
    } else {
        g=texelFetch(u_cfa, mirroredCfa(t, u_off, u_insize), 0).r;
        raw=texelFetch(u_cfa, mirroredCfa(s, u_off, u_insize), 0).r;
    }
#else
    float g = texelFetch(u_cfa, mirroredCfa(t, u_off, u_insize), 0).r;
    float raw = texelFetch(u_cfa, mirroredCfa(s, u_off, u_insize), 0).r;
#endif
    // The outer two sites are outside the reconstruction halo. Avoid stencil reads there.
    float estimate = inside(s, 2) ? estimateGreen(s) : raw;
    vec4 pair = vec4(estimate, raw, g, g);
    // R/B is on the right in odd rows. Always store the left site first.
    imageStore(img_out, dst, phase == 0 ? pair : pair.zwxy);
}
