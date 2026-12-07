precision highp float;
precision highp sampler2D;

// Extracts a halo-expanded band from the full input, rotated into display
// orientation. Coordinates are display-oriented; the inverse rotation maps
// each texel back into the input image.
uniform sampler2D InputBuffer;
uniform ivec2 u_outOrigin;   // display coords of this band's top-left
uniform ivec2 u_fullSize;    // display-oriented full size
uniform ivec2 u_inFull;      // unrotated input size
uniform int rotation;        // 0, 90, 180, 270
uniform bool mirror;
out vec4 Output;

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    ivec2 o = u_outOrigin + p;
    if (any(lessThan(o, ivec2(0))) || any(greaterThanEqual(o, u_fullSize))) return;
    if (mirror) o.y = u_fullSize.y - 1 - o.y;
    ivec2 inCoord;
    switch (rotation) {
        case 90:  inCoord = ivec2(o.y, u_inFull.y - 1 - o.x); break;
        case 180: inCoord = ivec2(u_inFull.x - 1 - o.x, u_inFull.y - 1 - o.y); break;
        case 270: inCoord = ivec2(u_inFull.x - 1 - o.y, o.x); break;
        default:  inCoord = o; break;
    }
    Output = texelFetch(InputBuffer, clamp(inCoord, ivec2(0), u_inFull - 1), 0);
}
