precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Low;
uniform sampler2D Chroma;
uniform ivec2 FullSize;
uniform int ColorScale;
uniform int Factor;
out vec4 Output;

// Pool the corrected block means and their within-block RGB variance.
// Weight partial edge blocks by their actual number of sensor sites.
void main() {
    ivec2 start = ivec2(gl_FragCoord.xy) * Factor;
    ivec2 end = min(start + Factor, textureSize(Low, 0));
    vec3 first = texelFetch(Low, start, 0).rgb + texelFetch(Chroma, start, 0).rgb;
    vec3 sum = vec3(0);
    float energy = 0.0, mass = 0.0;
    for (int y = start.y; y < end.y; ++y) {
        for (int x = start.x; x < end.x; ++x) {
            ivec2 p = ivec2(x, y);
            ivec2 span = min(ivec2(ColorScale), FullSize - p * ColorScale);
            float count = float(span.x * span.y);
            vec4 cell = texelFetch(Low, p, 0);
            vec3 d = (cell.rgb - first) + texelFetch(Chroma, p, 0).rgb;
            sum += count * d;
            energy += count * (cell.a * cell.a + dot(d, d) / 3.0);
            mass += count;
        }
    }
    vec3 delta = sum / mass;
    Output = vec4(first + delta, sqrt(max(energy / mass - dot(delta, delta) / 3.0, 0.0)));
}
