#include <utils/import_amaze.glsl>
// AMaZE pass 8: populate G at R/B sites + hvwt firming (C++ lines 971-988)
uniform sampler2D u_hvwt; // @post-r32f — pre-firming hvwt (with area updates)
uniform sampler2D u_cd2;     // vcd', hcd'
uniform sampler2D u_nyq2; // @post-r32f
uniform sampler2D u_grad;    // cfa rides in .a (written by gradcd)

float hv(ivec2 q) { return texelFetch(u_hvwt, ivec2(q.x & ~1, q.y), 0).r; }
float Cf(ivec2 q) { return texelFetch(u_grad, q, 0).a; }

layout(binding = 0, rgba16f) writeonly uniform image2D img_gd;
layout(binding = 1, r32f) writeonly uniform image2D img_hv;
void emit_gd(ivec2 p, vec4 v) { imageStore(img_gd, p, v); }
void emit_hv(ivec2 p, float v) { imageStore(img_hv, p, vec4(v)); }

float firm(ivec2 s) {   // firming of hvwt at R/B site s
    float own = hv(s);
    float alt = 0.25 * (hv(s + ivec2(1, 1)) + hv(s + ivec2(1, -1)) + hv(s + ivec2(-1, -1)) + hv(s + ivec2(-1, 1)));
    return abs(0.5 - own) < abs(0.5 - alt) ? alt : own;
}
float colorDifference(ivec2 site, float weight) {
    vec2 cd = texelFetch(u_cd2, site, 0).rg;
    return weight * cd.r + (1.0 - weight) * cd.g;
}

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy) * ivec2(2, 1);
    if (any(greaterThanEqual(p, u_size))) return;
    ivec2 next = p + ivec2(1, 0);
    ivec2 s = ivec2(site_x(p), p.y);
    vec4 gd = vec4(Cf(p), 0.0, 0.0, 0.0);
    float nextGreen = Cf(next);
    float weight = 0.0;
    if (inside(s, 8)) {
        weight = firm(s);
        gd.g = colorDifference(s, weight);
        float green = Cf(s) + gd.g;
        if (texelFetch(u_nyq2, p, 0).r > 0.5) {
            gd.b = sq(green - 0.5 * (Cf(s + ivec2(-1, 0)) + Cf(s + ivec2(1, 0))));
            gd.a = sq(green - 0.5 * (Cf(s + ivec2(0, -1)) + Cf(s + ivec2(0, 1))));
        }
        if (s.x == p.x) gd.r = green;
        // Keep the odd pixel's interpolation at its own coordinate. Reusing
        // green here changes FP16 rounding on some GLSL compilers.
        else nextGreen = Cf(next) + colorDifference(next, weight);
    }
    emit_hv(p, weight);
    emit_hv(next, 0.0);
    emit_gd(p, gd);
    emit_gd(next, vec4(nextGreen, 0.0, 0.0, 0.0));
}
