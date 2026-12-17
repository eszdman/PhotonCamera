#include <utils/import_amaze.glsl>
uniform sampler2D u_axes;
#include <utils/import_amaze_mirror.glsl>
// @post-rg16f img_out
layout(binding = 0, rgba16f) writeonly uniform image2D img_out;
vec2 cost(ivec2 p) { return texelFetch(u_axes, p, 0).zw; }
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy) * ivec2(2,1);
    if (any(greaterThanEqual(p, u_size))) return;
    ivec2 s = p + ivec2(p.y & 1, 0), t = p + ivec2(1 - (p.y & 1), 0);
    float g = texelFetch(u_cfa, mirroredCfa(t, u_off, u_insize), 0).r;
    float raw = texelFetch(u_cfa, mirroredCfa(s, u_off, u_insize), 0).r;
    imageStore(img_out, t, vec4(g));
    // Only the outer two pixels of the 32-pixel scratch skirt are
    // skipped; the reconstruction halo reaches four pixels past the crop.
    if (!inside(s, 2)) return;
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
    imageStore(img_out, s, vec4(e*e - .0004, raw, 0., 0.));
}
