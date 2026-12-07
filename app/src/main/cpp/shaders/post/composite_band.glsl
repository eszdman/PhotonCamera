precision highp float;
precision highp sampler2D;

// Writes one display-oriented band into the full sink. The input band has
// halo rows; u_bandOrigin is the display-space origin of its first row.
uniform sampler2D InputBuffer;
uniform ivec2 u_outOrigin;
uniform ivec2 u_fullSize;
uniform int u_halo;
uniform sampler2D Watermark;
uniform int useWatermark;
out vec4 Output;

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    ivec2 dst = u_outOrigin + p;
    if (any(lessThan(dst, ivec2(0))) || any(greaterThanEqual(dst, u_fullSize))) return;
    ivec2 src = p + ivec2(0, u_halo);
    Output = texelFetch(InputBuffer, src, 0);
    if (useWatermark == 1) {
        vec2 watersize = vec2(textureSize(Watermark, 0));
        vec2 cr = vec2(dst) / vec2(u_fullSize) + vec2(0.0, -1.0);
        cr += vec2(0.0, 1.0 / 15.0);
        cr.x *= float(u_fullSize.x) / float(u_fullSize.y);
        cr.x /= watersize.x / watersize.y;
        cr.x *= 1.025;
        cr *= 15.0;
        if (cr.x >= 0.0 && cr.y >= 0.0) {
            vec4 water = texture(Watermark, cr);
            Output = mix(Output, water, water.a);
        }
    }
    Output = clamp(Output, 0.0, 1.0);
    Output.a = 1.0;
}
