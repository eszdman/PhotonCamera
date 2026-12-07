precision highp float;
precision highp sampler2D;

// Writes one display-oriented band. u_outOrigin is consumed by the shader
// generator to place the band in its sink; u_imageOrigin carries the band's
// absolute display origin for the watermark coordinate. The input band has
// halo rows; u_halo is the top halo.
uniform sampler2D InputBuffer;
uniform ivec2 u_outOrigin;
uniform ivec2 u_imageOrigin;
uniform ivec2 u_fullSize;
uniform ivec2 u_inFull;
uniform ivec2 u_crop;
uniform int rotation;
uniform int u_halo;
uniform sampler2D Watermark;
uniform int useWatermark;
out vec4 Output;

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    ivec2 dst = u_imageOrigin + p;
    if (any(lessThan(dst, ivec2(0))) || any(greaterThanEqual(dst, u_fullSize))) return;
    ivec2 src = p + ivec2(0, u_halo);
    Output = texelFetch(InputBuffer, src, 0);
    if (useWatermark == 1) {
        vec2 watersize = vec2(textureSize(Watermark, 0));
        // Same normalized coordinate the full-frame rotate shader builds before
        // applying the fixed watermark scale. Rotation 90/270 measure against
        // the unrotated texture, matching addwatermark_rotate.glsl.
        vec2 cr;
        if (rotation == 90)
            cr = vec2(float(dst.x) / float(u_inFull.x),
                      (float(dst.y) - float(u_inFull.x)) / float(u_inFull.y));
        else if (rotation == 270)
            cr = vec2(float(dst.x) / float(u_inFull.x),
                      (float(dst.y) - float(u_crop.x)) / float(u_inFull.y));
        else if (rotation == 180)
            cr = vec2(float(dst.x) / float(u_inFull.x),
                      (float(dst.y) - float(u_crop.y)) / float(u_inFull.y));
        else
            cr = vec2(float(dst.x) / float(u_inFull.x),
                      (float(dst.y) - float(u_inFull.y)) / float(u_inFull.y));
        cr += vec2(0.0, 1.0 / 15.0);
        cr.x *= float(u_inFull.x) / float(u_inFull.y);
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
