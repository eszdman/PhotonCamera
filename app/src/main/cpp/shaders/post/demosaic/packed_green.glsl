// RawBuffer reports the logical CFA width. Select the Bayer phase per pixel
// and leave any unused lanes at the end of the row zero.
out vec4 Output;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy) * ivec2(4, 1);
    int width = textureSize(RawBuffer, 0).x;
    Output = vec4(0.0);
    for (int i = 0; i < 4 && p.x + i < width; ++i)
        Output[i] = greenAt(p + ivec2(i, 0));
}
