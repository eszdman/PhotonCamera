precision highp float;

// Quantize a packed RGBA1010102 display sink to RGBA8 for the 8-bit Ultra HDR
// gain-map analysis and for encoder fallbacks.
uniform sampler2D InputBuffer;
out vec4 Output;

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    Output = texelFetch(InputBuffer, p, 0);
}
