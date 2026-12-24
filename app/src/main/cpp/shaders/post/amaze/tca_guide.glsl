#include <utils/import_amaze.glsl>
uniform sampler2D u_axes;
#include <utils/import_amaze_mirror.glsl>
layout(binding = 0, rgba16f) writeonly uniform image2D img_out;
vec2 cost(ivec2 p) { return texelFetch(u_axes, p, 0).zw; }
float estimateGreen(ivec2 s) {
    vec4 a = texelFetch(u_axes, s, 0);
    vec2 c = 4.0 * a.zw + .002;
    for (int i=-1; i<=1; i+=2) {
        c += 2.0 * (cost(s + ivec2(i,0)) + cost(s + ivec2(0,i)));
        c += cost(s+ivec2(i,1)) + cost(s+ivec2(i,-1));
        for (int j=-1; j<=1; j+=2)
            c += .75 * (cost(s + ivec2(i,2*j)) + cost(s + ivec2(2*i,j)));
        c += cost(s + ivec2(2*i,0)) + cost(s + ivec2(0,2*i));
    }
    // Inverse-cubic direction confidence. Cross-multiply to avoid
    // inverting small residuals; keep the accumulator in float32.
    c = c * c * c;
    float e = max(dot(c.yx, a.xy) / (c.x + c.y), .02);
    return e*e - .0004;
}

void main() {
    ivec2 dst = ivec2(gl_GlobalInvocationID.xy);
    ivec2 p = dst * ivec2(2, 1);
    if (any(greaterThanEqual(p, u_size))) return;
    int phase = p.y & 1;
    ivec2 s = p + ivec2(phase, 0), t = p + ivec2(1 - phase, 0);
    float g = texelFetch(u_cfa, mirroredCfa(t, u_off, u_insize), 0).r;
    float raw = texelFetch(u_cfa, mirroredCfa(s, u_off, u_insize), 0).r;
    // The outer two sites are outside the reconstruction halo. Avoid stencil reads there.
    float estimate = inside(s, 2) ? estimateGreen(s) : raw;
    vec4 pair = vec4(estimate, raw, g, g);
    // R/B is on the right in odd rows. Always store the left site first.
    imageStore(img_out, dst, phase == 0 ? pair : pair.zwxy);
}
