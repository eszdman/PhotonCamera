//
// Created by eszdman on 21.11.2026.
//

uniform sampler2D Base;
uniform sampler2D Scene;
// Absolute display-space origin of the base band and the full output size.
uniform ivec2 u_inOrigin;
uniform ivec2 u_fullSize;
layout(std430,binding=2) buffer Medians { uint histogram[]; };
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy) + u_inOrigin;
    if (any(greaterThanEqual(p, u_fullSize))) return;
    ivec2 local = p - u_inOrigin;
    uvec3 rgb = uvec3(round(texelFetch(Base,local,0).rgb * 255.0));
    atomicAdd(histogram[rgb.r],1u);
    atomicAdd(histogram[rgb.g],1u);
    atomicAdd(histogram[rgb.b],1u);
    if (all(equal(p % 3, ivec2(0)))) {
        uint bin = uint(clamp(texelFetch(Scene,p,0).r * 255.0, 0.0, 255.0));
        atomicAdd(histogram[256u+bin],1u);
    }
}
