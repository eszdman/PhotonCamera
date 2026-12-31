#include <utils/import_amaze.glsl>
#include <amaze/tca4pyr_light.glsl>
uniform sampler2D u_pair;
uniform ivec2 u_inner;
uniform ivec2 u_outoff;
layout(binding = 0, rgba32f) writeonly uniform image2D img_region;

// Pool 4x4 pixels per cell, globally phased even if the tile starts at 2 mod 4.
// The 9x9 window spans 36 pixels. Furthest tap is 21 px from its output;
// the 32 px skirt also covers axes + guide. Only padded lanes need clamping.
const int coarseW=LW, coarseH=LH, coarseStride=coarseW+8;
shared uvec2 cells[coarseStride*(coarseH+8)];
shared vec4 rowA[coarseW*(coarseH+8)];
shared uvec2 sides[coarseW*(coarseH+8)];
vec3 residual(ivec2 s) {
    vec4 r=texelFetch(u_pair,s,0);
    vec4 b=texelFetch(u_pair,s+ivec2(0,1),0);
    vec4 g=vec4(light(r.x),light(r.z),light(b.x),light(b.z));
    vec4 detail=g-dot(g,vec4(.25));
    return vec3(light(r.y)-g.x,light(b.w)-g.w,.25*dot(detail,detail));
}
void poolCoarse() {
    ivec2 base=4*ivec2(gl_WorkGroupID.xy)*ivec2(LW,LH)+u_inner-(u_outoff&ivec2(3));
    for(int i=int(gl_LocalInvocationIndex);i<coarseStride*(coarseH+8);i+=LW*LH) {
        ivec2 p=base+4*(ivec2(i%coarseStride,i/coarseStride)-5);
        ivec2 s=clamp(p/ivec2(2,1),ivec2(0),textureSize(u_pair,0)-ivec2(2,4));
        vec3 d=.25*(residual(s)+residual(s+ivec2(1,0))+residual(s+ivec2(0,2))+residual(s+ivec2(1,2)));
        cells[i]=uvec2(packHalf2x16(d.xy),floatBitsToUint(d.z));
    }
}
vec4 poolTap(int j) {
    vec2 d=unpackHalf2x16(cells[j].x);
    return vec4(d,dot(d,d),uintBitsToFloat(cells[j].y));
}
// Sum three horizontal bands. Recover the center from their mean.
void poolRow(int i) {
    int j=i/coarseW*coarseStride+i%coarseW;
    vec4 l=poolTap(j)+poolTap(j+1)+poolTap(j+2);
    vec4 m=poolTap(j+3)+poolTap(j+4)+poolTap(j+5);
    vec4 r=poolTap(j+6)+poolTap(j+7)+poolTap(j+8);
    rowA[i]=(l+m+r)/9.;
    sides[i]=uvec2(packHalf2x16(l.xy/3.),packHalf2x16(r.xy/3.));
}
vec4 poolColumns() {
    int i=int(gl_LocalInvocationIndex);
    vec4 v=vec4(0.);
    float energy=0.;
    for(int y=0;y<9;y+=3) {
        int a=i+y*coarseW, b=a+coarseW, c=b+coarseW;
        vec4 avg=(rowA[a]+rowA[b]+rowA[c])/3.;
        vec2 l=(unpackHalf2x16(sides[a].x)+unpackHalf2x16(sides[b].x)+unpackHalf2x16(sides[c].x))/3.;
        vec2 r=(unpackHalf2x16(sides[a].y)+unpackHalf2x16(sides[b].y)+unpackHalf2x16(sides[c].y))/3.;
        vec2 m=3.*avg.xy-l-r;
        energy+=dot(l,l)+dot(m,m)+dot(r,r);
        v+=avg;
    }
    v/=3.;
    float mean2=dot(v.xy,v.xy);
    float power=max(v.z-mean2,0.);
    float persist=max(0.,energy/9.-mean2)/(power+1.e-7);
    // 4 -> 12 -> 36 px: alias hues should cancel, unlike a consistent tint.
    // Test both the variation left at 12 px and the signed 36 px mean
    // relative to 4 px chroma power, not just an absolute colour threshold.
    float detail = smoothstep(.001,.003,power);
    float color = smoothstep(.16,.42,mean2/(power+.0001));
    float wide = smoothstep(.0006,.0013,power)*smoothstep(.0015,.003,v.w-.035*tile.rootToe)
               * smoothstep(.65,1.,v.w/(power+1e-7))
               * (1.-smoothstep(.14,.26,persist-.03*detail*smoothstep(.85,1.4,v.w/(power+.0001))))
               * (1.-smoothstep(.0013,.003,mean2)) * (1.-color);
    return vec4(v.xy,wide,0.);
}

void main() {
    poolCoarse();
    barrier();
    for(int i=int(gl_LocalInvocationIndex);i<coarseW*(coarseH+8);i+=LW*LH) poolRow(i);
    barrier();
    ivec2 dst=ivec2(gl_GlobalInvocationID.xy);
    if(any(greaterThanEqual(dst,imageSize(img_region)))) return;
    imageStore(img_region,dst,poolColumns());
}
