#define INPUT_RGB 0

uniform sampler2D InputBuffer;
uniform ivec2 inputSize;
out vec4 Output;

const float kernel[5] = float[5](1.0, 4.0, 6.0, 4.0, 1.0);

#if INPUT_RGB == 1
// Keep the RGB dot product inside the original filter loop. Sharing the
// converted taps between lanes can change rounding at FP16 boundaries.
float reduceRgb(ivec2 center) {
    float sum = 0.0;
    for (int y = -2; y <= 2; ++y) {
        for (int x = -2; x <= 2; ++x) {
            ivec2 p = clamp(center + ivec2(x, y), ivec2(0), inputSize - 1);
            float luma = dot(texelFetch(InputBuffer, p, 0).rgb, vec3(0.2126, 0.7152, 0.0722));
            sum += luma * kernel[x+2] * kernel[y+2];
        }
    }
    return sum / 256.0;
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy) * ivec2(8, 2);
    Output = vec4(0.0);
    for (int i = 0; i < 4 && p.x + 2*i < inputSize.x; ++i)
        Output[i] = reduceRgb(p + ivec2(2*i, 0));
}
#else
float luma(int x, int y) {
    return texelFetch(InputBuffer, ivec2(x, y), 0).r;
}

// x is four-aligned. The logical fetch clamps individual samples in a
// partial block so padding never contributes to the next pyramid level.
vec4 rowBlock(int x, int y) {
    if (x + 4 <= inputSize.x) return block_InputBuffer(ivec2(x >> 2, y));
    return vec4(luma(x, y), luma(x+1, y), luma(x+2, y), luma(x+3, y));
}

void main() {
    // Four 2:1 reductions share eleven source samples per row.
    ivec2 center = ivec2(gl_FragCoord.xy) * ivec2(8, 2);
    vec4 sum = vec4(0.0);
    int x = center.x;
    for (int j = -2; j <= 2; ++j) {
        int y = clamp(center.y + j, 0, inputSize.y - 1);
        vec4 a = rowBlock(x, y), b = rowBlock(x+4, y);
        float wy = kernel[j+2];
        sum += vec4(luma(x-2, y), a.xz, b.x) * wy;
        sum += vec4(luma(x-1, y), a.yw, b.y) * 4.0 * wy;
        sum += vec4(a.xz, b.xz) * 6.0 * wy;
        sum += vec4(a.yw, b.yw) * 4.0 * wy;
        sum += vec4(a.z, b.xz, luma(x+8, y)) * wy;
    }
    ivec4 centers = x + ivec4(0, 2, 4, 6);
    Output = mix(vec4(0.0), sum / 256.0, lessThan(centers, ivec4(inputSize.x)));
}
#endif
