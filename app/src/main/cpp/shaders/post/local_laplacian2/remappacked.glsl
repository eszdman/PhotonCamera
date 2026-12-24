#define ANCHORS 24

uniform sampler2D InputBuffer; // downscaled luma Gaussian (level S)
#include "remap.glsl"
uniform ivec2 columnSize; // one column's (w, h)

out vec4 Output;

// One column per four anchors, in order from R to A.
// The per-anchor pyramids must be
// built FROM these remapped images (reduces the remapped image,
// not the other way round): the tone compression has to be averaged into
// the pyramid reduction, applying the curve to the reduced values instead
// compresses nothing and pushes blacks down.
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    int group = p.x / columnSize.x;
    ivec2 q = ivec2(p.x - group * columnSize.x, p.y);
    float g = clamp(texelFetch(InputBuffer, q, 0).r, 0.0, 1.0);
    // the anchor sits exactly on a LUT row centre, so bilinear filtering
    // returns that row's curve
    vec4 anchors = (float(4 * group) + vec4(.5, 1.5, 2.5, 3.5)) / float(ANCHORS);
    Output = vec4(remap(g, anchors.x), remap(g, anchors.y), remap(g, anchors.z), remap(g, anchors.w));
}
