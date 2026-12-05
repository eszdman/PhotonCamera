uniform sampler2D Source;
out vec4 Output;
void main() {
    ivec2 p = 2 * ivec2(gl_FragCoord.xy);
    Output = .25 * (texelFetch(Source, p, 0) + texelFetch(Source, p + ivec2(1,0), 0) +
                    texelFetch(Source, p + ivec2(0,1), 0) + texelFetch(Source, p + 1, 0));
}
