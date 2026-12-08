precision highp float;
precision highp sampler2D;

// Extracts a halo-expanded band from the full input, mapping display
// coordinates back into the unrotated image exactly like
// addwatermark_rotate.glsl (including its edge-clamped, non-minus-one
// rotation convention). u_inOrigin is the input-space origin of the bound
// texture: (0,0) for the full image, or the band origin when the Laplacian's
// finest reconstruction is fused into the tail.
uniform sampler2D InputBuffer;
uniform ivec2 u_outOrigin;   // display coords of this band's top-left
uniform ivec2 u_fullSize;    // display-oriented full size
uniform ivec2 u_inFull;      // unrotated input size
uniform ivec2 u_crop;        // cropSize from the rotate stage
uniform ivec2 u_inOrigin;    // origin of InputBuffer in unrotated input coords
uniform int rotation;        // 0, 90, 180, 270
uniform bool mirror;
out vec4 Output;

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    ivec2 o = u_outOrigin + p;
    if (any(lessThan(o, ivec2(0))) || any(greaterThanEqual(o, u_fullSize))) return;
    int x = o.x, y = o.y;
    ivec2 inCoord;
    switch (rotation) {
        case 90:  inCoord = ivec2(y, u_inFull.y - x); break;
        case 180: inCoord = ivec2(u_inFull.x - x, u_inFull.y - y); break;
        case 270: inCoord = ivec2(u_inFull.x - y, x); break;
        default:  inCoord = ivec2(x, y); break;
    }
    if (mirror) {
        switch (rotation) {
            case 90:  inCoord = ivec2(y, u_inFull.y - (u_crop.y - x)); break;
            case 180: inCoord = ivec2(u_inFull.x - x, y); break;
            case 270: inCoord = ivec2(u_inFull.x - y, u_crop.y - x); break;
            default:  inCoord = ivec2(x, u_inFull.y - y); break;
        }
    }
    // The full-frame rotate pass marks its input zero-border, so the clamped
    // rotation edge is black rather than repeated. Preserve that convention.
    if (any(lessThan(inCoord, ivec2(0))) || any(greaterThanEqual(inCoord, u_inFull))) {
        Output = vec4(0.0);
        return;
    }
    ivec2 tile = clamp(inCoord - u_inOrigin, ivec2(0), ivec2(textureSize(InputBuffer, 0)) - 1);
    Output = texelFetch(InputBuffer, tile, 0);
}
