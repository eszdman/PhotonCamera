#include <utils/import_amaze.glsl>
// AMaZE pass 7: area interpolation in nyquist regions (C++ lines 931-967).
// The bounding-box test is disabled: processing is gated per site by the
// dilated nyquist flags only.
uniform sampler2D u_nyq2; // @post-r32f
uniform sampler2D u_grad;  // cfa rides in .a (written by gradcd)

// The hvwt pass initialized the output. Revisit only flagged R/B sites.
float n2(ivec2 q) {
    q.x &= ~1;
    return texelFetch(u_nyq2, clamp(q, ivec2(0), u_size - 1), 0).r;
}
float Cf(ivec2 q) { return texelFetch(u_grad, clamp(q, ivec2(0), u_size - 1), 0).a; }

layout(binding = 0, r32f) writeonly uniform image2D img_out;
void emit(ivec2 p, float v) { imageStore(img_out, p, vec4(v)); }
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy) * ivec2(2, 1);
    if (p.x >= u_size.x || p.y >= u_size.y) return;

    ivec2 s = ivec2(site_x(p), p.y);
    if (n2(s) < 0.5) return;
    float sumcfa = 0.0, sumh = 0.0, sumv = 0.0, sumsqh = 0.0, sumsqv = 0.0, areawt = 0.0;
    for (int j = -6; j <= 6; j += 2) {
        for (int k = -6; k <= 6; k += 2) {
            ivec2 q = s + ivec2(j, k);
            if (n2(q) > 0.5) {
                float cf = Cf(q);
                sumcfa += cf;
                sumh += Cf(q + ivec2(-1, 0)) + Cf(q + ivec2(1, 0));
                sumv += Cf(q + ivec2(0, -1)) + Cf(q + ivec2(0, 1));
                sumsqh += sq(cf - Cf(q + ivec2(-1, 0))) + sq(cf - Cf(q + ivec2(1, 0)));
                sumsqv += sq(cf - Cf(q + ivec2(0, -1))) + sq(cf - Cf(q + ivec2(0, 1)));
                areawt += 1.0;
            }
        }
    }
    sumh = sumcfa - 0.5 * sumh;
    sumv = sumcfa - 0.5 * sumv;
    areawt = 0.5 * areawt;
    float hcdvar = EPSSQ + abs(areawt * sumsqh - sumh * sumh);
    float vcdvar = EPSSQ + abs(areawt * sumsqv - sumv * sumv);
    emit(p, hcdvar / (vcdvar + hcdvar));
}
