precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Cells;
uniform vec2 NoiseModel;
uniform int WideScale;
uniform float Strength;
out vec4 Output;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    ivec2 last = textureSize(Cells, 0) - 1;
    vec3 center = texelFetch(Cells, p, 0).rgb;
    const float kernel[9] = float[9](1., 4., 8., 12., 14., 12., 8., 4., 1.);
    const vec3 luma = vec3(1.0 / 3.0);
    vec3 delta = vec3(0.0);
    vec2 second = vec2(0.0);
    float unresolved = 0.0;
    for (int y = -4; y <= 4; ++y) {
        for (int x = -4; x <= 4; ++x) {
            float w = kernel[x + 4] * kernel[y + 4] / 4096.0;
            vec4 cell = texelFetch(Cells, clamp(p + ivec2(x, y), ivec2(0), last), 0);
            vec3 d = cell.rgb - center;
            float expected = NoiseModel.x * max(dot(cell.rgb, luma), 0.0) + NoiseModel.y;
            unresolved += w * max(cell.a * cell.a - expected, 0.0);
            float dy = dot(d, luma);
            vec3 dc = d - dy;
            delta += w * d;
            second += w * vec2(dy * dy, dot(dc, dc) / 3.0);
        }
    }
    float dy = dot(delta, luma);
    vec3 dc = delta - dy;
    // Estimate power in the band being corrected. Fine grain inside a cell
    // is already averaged out of the cell means.
    vec2 power = max(second - vec2(dy * dy, dot(dc, dc) / 3.0), vec2(0.0));
    float level = max(dot(center + delta, luma), 0.0);
    float pixelNoise = NoiseModel.x * level + NoiseModel.y;
    float noise = Strength * pixelNoise / float(WideScale);
    // Fine variation above the predicted pixel noise can come from texture or
    // edges narrower than a block. Retain that evidence in both channels.
    power += unresolved;
    // Observed band power includes noise. The local Wiener smoothing fraction
    // is noise / observed power, bounded to one in noise-dominated regions.
    vec2 smoothFraction = noise / max(power, vec2(max(noise, 1e-12)));
    Output = vec4(smoothFraction.x * dy + smoothFraction.y * dc, 0.0);
}
