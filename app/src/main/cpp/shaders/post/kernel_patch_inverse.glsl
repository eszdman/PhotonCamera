precision highp float;
precision highp int;
precision highp sampler2D;
#include "kernel_patch_basis.glsl"
uniform sampler2D Delta;
uniform sampler2D Base;
layout(rgba16f, binding = 0) writeonly uniform image2D Rows;
uniform int OriginY;
uniform int FirstPatch;
void main() {
    ivec2 p = 2 * (ivec2(gl_GlobalInvocationID.xy) + ivec2(0, FirstPatch));
    if (any(greaterThanEqual(p, textureSize(Delta, 0)))) return;
    vec4 value[4];
    float capacity = 1.;
    vec4 coeff[4];
    for (int k = 0; k < 4; ++k)
        coeff[k] = texelFetch(Delta, p + ivec2(k & 1, k / 2), 0);
    for (int j = 0; j < 4; ++j) {
        vec4 v = coeff[0] * basis[0][j] + coeff[1] * basis[1][j] + coeff[2] * basis[2][j] + coeff[3] * basis[3][j];
        for (int i = 0; i < 4; ++i) {
            float d = dot(v, column(i));
            value[j][i] = d;
            vec3 rgb = texelFetch(Base, p + ivec2(i, j + OriginY), 0).rgb;
            if (d < 0.) capacity = min(capacity, min(rgb.r, min(rgb.g, rgb.b)) / (-d));
        }
    }
    for (int row = 0; row < 4; ++row) {
        ivec2 dst = p + ivec2(row & 1, row / 2);
        imageStore(Rows, dst, value[row] * capacity);
    }
}
