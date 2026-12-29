#include "constrained_input.glsl"
layout(rgba16f, binding=1) writeonly uniform image2D FieldOut;
layout(rgba16f, binding=2) writeonly uniform image2D RegionOut;

// Four central RGGB quads per 8x8 RAW tile. Replicate at a partial edge tile.
void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(p, textureSize(FieldOut, 0)))) return;
    ivec2 last = textureSize(InputBuffer, 0)/2 - 1;
    ivec2 q = 4*p + 1;
    vec4 v = .25 * (readQuad(min(q, last)) + readQuad(min(q + ivec2(1, 0), last))
                   + readQuad(min(q + ivec2(0, 1), last)) + readQuad(min(q + 1, last)));
    float green = .5 * (v.y + v.z);
    float witness = smoothstep(.77, .97, min(v.x, v.w)) * smoothstep(.04, .37, 1.-green);
    imageStore(FieldOut, p, vec4(smoothstep(.94, 1., vec3(v.x, green, v.w)), witness));
    float density = smoothstep(.85, .99, min(v.y, v.z)) * smoothstep(.55, .8, min(v.x, v.w));
    imageStore(RegionOut, p, density * vec4(1., v.x, smoothstep(.976, 1., v.x), smoothstep(.94, 1., v.w)));
}
