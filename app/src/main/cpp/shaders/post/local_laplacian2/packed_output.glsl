// FineBuffer reports logical pixels even when its storage is packed. Never
// evaluate a reconstruction stencil on a padding lane of the last texel.
out vec4 Output;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy) * ivec2(4, 1);
    int width = textureSize(FineBuffer, 0).x;
    Output = vec4(0.0);
    for (int i = 0; i < 4 && p.x + i < width; ++i)
        Output[i] = lumaAt(p + ivec2(i, 0));
}
