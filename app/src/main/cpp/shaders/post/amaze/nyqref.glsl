#include <utils/import_amaze.glsl>
// AMaZE pass 8b: nyquist refinement using G curvatures (C++ lines 994-1012).
// The bounding-box test is disabled: refinement runs wherever the dilated
// per-site flags say so.
uniform sampler2D u_gd;      // rgbgreen, dgrb0, dgrb2h, dgrb2v
uniform sampler2D u_cd2;
uniform sampler2D u_nyq2; // @post-r32f
uniform sampler2D u_grad;    // cfa rides in .a (written by gradcd)

ivec2 rbSlot(ivec2 p) { return ivec2(p.x & ~1, p.y); }
// Refinement can sample across a window edge. Clamp after mapping to the half grid.
ivec2 curvatureSlot(ivec2 p) { return clamp(rbSlot(p), ivec2(0), u_size - 1); }
float V(ivec2 p)   { return texelFetch(u_cd2, p, 0).r; }
float H(ivec2 p)   { return texelFetch(u_cd2, p, 0).g; }
float d2h(ivec2 p) { return texelFetch(u_gd, curvatureSlot(p), 0).b; }
float d2v(ivec2 p) { return texelFetch(u_gd, curvatureSlot(p), 0).a; }
float n2(ivec2 p)  { return texelFetch(u_nyq2, rbSlot(p), 0).r; }
float Cf(ivec2 p)  { return texelFetch(u_grad, p, 0).a; }

// @post-rg16f img_out
layout(binding = 0, rgba16f) writeonly uniform image2D img_out;
void emit(ivec2 p, vec4 v) { imageStore(img_out, p, v); }
float d0ref(ivec2 s) {   // refined colour difference at a nyquist R/B site
    float gvarh = EPSSQ + (GQUINC[0] * d2h(s)
        + GQUINC[1] * (d2h(s + ivec2(1, 1)) + d2h(s + ivec2(1, -1)) + d2h(s + ivec2(-1, -1)) + d2h(s + ivec2(-1, 1)))
        + GQUINC[2] * (d2h(s + ivec2(0, -2)) + d2h(s + ivec2(-2, 0)) + d2h(s + ivec2(2, 0)) + d2h(s + ivec2(0, 2)))
        + GQUINC[3] * (d2h(s + ivec2(2, 2)) + d2h(s + ivec2(2, -2)) + d2h(s + ivec2(-2, -2)) + d2h(s + ivec2(-2, 2))));
    float gvarv = EPSSQ + (GQUINC[0] * d2v(s)
        + GQUINC[1] * (d2v(s + ivec2(1, 1)) + d2v(s + ivec2(1, -1)) + d2v(s + ivec2(-1, -1)) + d2v(s + ivec2(-1, 1)))
        + GQUINC[2] * (d2v(s + ivec2(0, -2)) + d2v(s + ivec2(-2, 0)) + d2v(s + ivec2(2, 0)) + d2v(s + ivec2(0, 2)))
        + GQUINC[3] * (d2v(s + ivec2(2, 2)) + d2v(s + ivec2(2, -2)) + d2v(s + ivec2(-2, -2)) + d2v(s + ivec2(-2, 2))));
    return (H(s) * gvarv + V(s) * gvarh) / (gvarv + gvarh);
}
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy) * ivec2(2, 1);
    if (any(greaterThanEqual(p, u_size))) return;
    ivec2 next = p + ivec2(1, 0);
    ivec2 s = ivec2(site_x(p), p.y);
    vec2 base = texelFetch(u_gd, p, 0).rg;
    float nextGreen = texelFetch(u_gd, next, 0).r;
    if (n2(s) > 0.5) {
        base.g = d0ref(s);
        float refined = Cf(s) + base.g;
        if (s.x == p.x) base.r = refined;
        else nextGreen = refined;
    }
    emit(p, vec4(base, 0.0, 0.0));
    emit(next, vec4(nextGreen, 0.0, 0.0, 0.0));
}
