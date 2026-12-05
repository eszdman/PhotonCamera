precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D InputBuffer;
uniform int ColorScale;
out vec4 Output;

void main() {
    ivec2 start = ivec2(gl_FragCoord.xy) * ColorScale;
    ivec2 extent = min(ivec2(ColorScale), textureSize(InputBuffer, 0) - start);
    // Center the sum so a constant block has exactly zero coarse correction,
    // including partial blocks whose area is not a power of two.
    vec3 first = texelFetch(InputBuffer, start, 0).rgb;
    vec3 sumDelta = vec3(0);
    float energy = 0.0;
    for (int y = 0; y < extent.y; ++y)
        for (int x = y == 0 ? 1 : 0; x < extent.x; ++x) {
            vec3 delta = texelFetch(InputBuffer, start + ivec2(x, y), 0).rgb - first;
            sumDelta += delta;
            energy += dot(delta, delta) / 3.0;
        }
    float count = float(extent.x * extent.y);
    vec3 delta = sumDelta / count;
    Output = vec4(first + delta, sqrt(max(energy / count - dot(delta, delta) / 3.0, 0.0)));
}
