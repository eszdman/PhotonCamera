// AMaZE pass 0: fetch one tile of the CFA into its padded staging window.
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp image2D;
layout(local_size_x = 8, local_size_y = 8) in;

uniform sampler2D u_in; // @post-r32f — full-resolution CFA (rgba16f), mosaic in .r, [0, 1]
uniform ivec2 u_insize;       // full (W, H)
uniform ivec2 u_off;          // window origin in full-image coords (ox - B - 16, oy - B - 16)
uniform ivec2 u_size;         // padded window size (tile + 2*B + 32)
layout(binding = 0, r32f) writeonly uniform highp image2D img_out;

#import amaze_mirror

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (p.x >= u_size.x || p.y >= u_size.y) return;
    ivec2 s = mirroredCfa(p, u_off, u_insize);
    imageStore(img_out, p, vec4(texelFetch(u_in, s, 0).r));
}
