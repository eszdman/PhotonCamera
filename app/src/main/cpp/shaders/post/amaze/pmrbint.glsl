#include <utils/import_amaze.glsl>
// AMaZE pass 11: pmwt firming + R+B interpolation (C++ lines 1241-1251)
uniform sampler2D u_rbpm;   // rbm, rbp, pmwt
uniform sampler2D u_grad;   // cfa rides in .a (written by gradcd)

float pm(ivec2 q) { return texelFetch(u_rbpm, ivec2(q.x >> 1, q.y), 0).b; }

layout(binding = 0, rgba16f) writeonly uniform image2D img_out;
vec2 interpolateRB(ivec2 p) {
    ivec2 s = ivec2(site_x(p), p.y);
    if (!inside(s, 10)) return vec2(0.0);
    vec3 diagonal = texelFetch(u_rbpm, ivec2(p.x >> 1, p.y), 0).rgb;
    float own = diagonal.b;
    float alt = 0.25 * (pm(s + ivec2(1, 1)) + pm(s + ivec2(1, -1)) + pm(s + ivec2(-1, -1)) + pm(s + ivec2(-1, 1)));
    float pmf = abs(0.5 - own) < abs(0.5 - alt) ? alt : own;
    float rbint = 0.5 * (texelFetch(u_grad, s, 0).a + diagonal.r * (1.0 - pmf) + diagonal.g * pmf);
    return vec2(pmf, rbint);
}

void main() {
    // Two R/B sites span four CFA columns. The inside guard also zeroes
    // the unused BA lanes when the window has an odd number of pairs.
    ivec2 dst = ivec2(gl_GlobalInvocationID.xy);
    ivec2 p = dst * ivec2(4, 1);
    if (any(greaterThanEqual(p, u_size))) return;
    imageStore(img_out, dst, vec4(interpolateRB(p), interpolateRB(p + ivec2(2, 0))));
}
