precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Cells;
uniform sampler2D KernelsMap;
uniform vec2 MapOrigin;
uniform vec2 MapExtent;
uniform vec2 NoiseModel;
uniform ivec2 FullSize;
uniform int BlockWidth;
uniform float Strength;
layout(rgba16f, binding = 0) writeonly uniform image2D Output;
#include "kernel_nlm_map.glsl"

// Search every other cell out to four cells. Compare adjacent samples within
// each patch, including the intermediate cells skipped by the search grid.
const int halo = 5;
const int pitch = int(gl_WorkGroupSize.x) + 2 * halo;
const int rows = int(gl_WorkGroupSize.y) + 2 * halo;
shared vec4 cells[pitch * rows];

void main() {
    ivec2 start = ivec2(gl_WorkGroupID.xy * gl_WorkGroupSize.xy) - halo;
    ivec2 last = textureSize(Cells, 0) - 1;
    for (int i = int(gl_LocalInvocationIndex); i < pitch * rows; i += int(gl_WorkGroupSize.x * gl_WorkGroupSize.y)) {
        ivec2 pos = clamp(start + ivec2(i % pitch, i / pitch), ivec2(0), last);
        cells[i] = texelFetch(Cells, pos, 0);
    }
    barrier();
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThan(p, last))) return;
    int at = (int(gl_LocalInvocationID.y) + halo) * pitch + int(gl_LocalInvocationID.x) + halo;
    const int offsets[4] = int[4](-1, 1, -pitch, pitch);
    vec4 center = cells[at];
    vec3 reference[4];
    float scatter = center.a;
    for (int i = 0; i < 4; ++i) {
        vec4 neighbor = cells[at + offsets[i]];
        reference[i] = neighbor.rgb;
        scatter = min(scatter, neighbor.a);
    }

    // Within-block RMS survives pooling. Use the quietest nearby block to
    // correct underestimated shadow noise, with the sensor profile as an anchor.
    float modeled = max(NoiseModel.x * max(dot(center.rgb, vec3(1./3.)), 0.) + NoiseModel.y, 1e-12);
    float variance = Strength * clamp(scatter * scatter, modeled, 8. * modeled) / float(BlockWidth);
    ivec2 first = p * BlockWidth;
    vec3 q = kernelPrecision(0.5 * vec2(first + min(first + BlockWidth, FullSize)));
    q *= inversesqrt(max(q.x*q.z - q.y*q.y, 1e-12));

    vec3 sum = vec3(0.);
    float mass = 1.;
    for (int y = -4; y <= 4; y += 2) {
        for (int x = -4; x <= 4; x += 2) {
            if (x == 0 && y == 0) continue;
            int other = at + y*pitch + x;
            vec3 delta = cells[other].rgb - center.rgb;
            float energy = 2. * dot(delta, delta);
            for (int i = 0; i < 4; ++i) {
                vec3 d = cells[other + offsets[i]].rgb - reference[i];
                energy += dot(d, d);
            }
            // Six RGB samples of weight (center counted twice). Compensate
            // for noise energy in the patch difference before range weighting.
            float distance = max(energy / max(18. * variance, 1e-12) - 0.65, 0.);
            float spatial = exp(-0.0625 * max(dot(q, vec3(y*y, 2*y*x, x*x)), 0.));
            float weight = spatial / (1. + distance*distance);
            sum += weight * delta;
            mass += weight;
        }
    }
    imageStore(Output, p, vec4(sum / mass, 0.));
}
