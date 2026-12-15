#include <utils/import_amaze.glsl>
// AMaZE pass 11: pmwt firming + R+B interpolation (C++ lines 1241-1251)
uniform sampler2D u_rbpm;   // rbm, rbp, pmwt
uniform sampler2D u_grad;   // cfa rides in .a (written by gradcd)

float pm(ivec2 q) { return texelFetch(u_rbpm, ivec2(q.x & ~1, q.y), 0).b; }

// @post-rg16f img_out
layout(binding = 0, rgba16f) writeonly uniform image2D img_out;
void emit(ivec2 p, vec4 v) { imageStore(img_out, p, v); }
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy) * ivec2(2, 1);
    if (p.x >= u_size.x || p.y >= u_size.y) return;
    emit(p + ivec2(1, 0), vec4(0.0));
    ivec2 s = ivec2(site_x(p), p.y);
    if (!inside(s, 10)) { emit(p, vec4(0.0)); return; }
    float own = pm(s);
    float alt = 0.25 * (pm(s + ivec2(1, 1)) + pm(s + ivec2(1, -1)) + pm(s + ivec2(-1, -1)) + pm(s + ivec2(-1, 1)));
    float pmf = abs(0.5 - own) < abs(0.5 - alt) ? alt : own;
    float rbm = texelFetch(u_rbpm, p, 0).r;
    float rbp = texelFetch(u_rbpm, p, 0).g;
    float rbint = 0.5 * (texelFetch(u_grad, s, 0).a + rbm * (1.0 - pmf) + rbp * pmf);
    emit(p, vec4(pmf, rbint, 0.0, 0.0));
}
