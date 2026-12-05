precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Quarter;
uniform vec3 SensorGain;
uniform vec2 NoiseModel;
out vec4 Output;
const vec3 luma = vec3(.2126, .7152, .0722);
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec3 tensor = vec3(0.);
    for (int j = -1; j <= 1; ++j)
        for (int i = -1; i <= 1; ++i) {
            ivec2 q = p + ivec2(i, j) * 2;
            vec3 sampleRGB = texelFetch(Quarter, q, 0).rgb;
            float var =
                max(1e-10, dot(vec3(.25, .5, .25), NoiseModel.x * max(sampleRGB, 0.) * SensorGain +
                                                       NoiseModel.y * SensorGain * SensorGain));
            vec3 gx = texelFetch(Quarter, q + ivec2(1, 0), 0).rgb -
                      texelFetch(Quarter, q - ivec2(1, 0), 0).rgb;
            vec3 gy = texelFetch(Quarter, q + ivec2(0, 1), 0).rgb -
                      texelFetch(Quarter, q - ivec2(0, 1), 0).rgb;
            float dx = dot(gx, luma), dy = dot(gy, luma);
            float len2 = dx * dx + dy * dy;
            tensor += vec3(dx * dx, dx * dy, dy * dy) * log(1. + len2 / (2. * var)) / max(len2, 1e-15);
        }
    tensor /= 9.;
    // Twice the smaller eigenvalue is large only for variation in two directions.
    // A small trace contribution keeps the response continuous near straight edges.
    float trace = tensor.x + tensor.z;
    float anisotropy = length(vec2(tensor.x - tensor.z, 2. * tensor.y));
    Output = vec4(max(trace - .98 * anisotropy, 0.));
}
