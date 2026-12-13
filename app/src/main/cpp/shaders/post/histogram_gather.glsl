// Gather the original lattice without interpolation or histogram quantization.
#define PIXEL_BITS 64
uniform sampler2D InputBuffer;
uniform int uStep;
layout(std430, binding=1) buffer Samples { uint samples[]; };

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    ivec2 extent = sizes[1];
#if PIXEL_BITS == 16
    // Each invocation owns one complete word, including odd-width row tails.
    int pitch = (extent.x + 1) / 2;
    if (p.x >= pitch || p.y >= extent.y) return;
    ivec2 src = ivec2(2 * p.x, p.y) * uStep;
    float a = texelFetch(InputBuffer, src, 0).r;
    float b = 2 * p.x + 1 < extent.x ? texelFetch(InputBuffer, src + ivec2(uStep, 0), 0).r : 0.0;
    samples[p.y * pitch + p.x] = packHalf2x16(vec2(a, b));
#else
    if (any(greaterThanEqual(p, extent))) return;
    int i = p.y * extent.x + p.x;
    vec4 value = texelFetch(InputBuffer, p * uStep, 0);
#if PIXEL_BITS == 32
    samples[i] = packUnorm4x8(value);
#else
    samples[2 * i] = packHalf2x16(value.rg);
    samples[2 * i + 1] = packHalf2x16(value.ba);
#endif
#endif
}
