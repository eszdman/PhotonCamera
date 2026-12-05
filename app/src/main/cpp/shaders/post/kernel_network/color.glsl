uniform sampler2D Sixteenth;
uniform sampler2D Quarter;
uniform sampler2D HalfStats;

uniform sampler2D Network;
uniform sampler2D Features;
out vec4 Output;
const vec3 luma = vec3(.2126, .7152, .0722);

void main() {
    vec2 uv = gl_FragCoord.xy / vec2(textureSize(Quarter, 0));
    vec2 stepUV = 16. / vec2(textureSize(Network, 0));
    vec3 center = texture(Quarter, uv).rgb;
    vec3 sigma = max(texture(HalfStats, uv).rgb, vec3(1e-6));
    vec2 chromaSigma = sqrt(sigma.rb * sigma.rb + sigma.gg * sigma.gg);
    vec2 correction = vec2(0.);
    float mass = 0.;
    for (int y = -2; y <= 2; ++y) {
        for (int x = -2; x <= 2; ++x) {
            vec3 delta = texture(Sixteenth, uv + vec2(x, y) * stepUV).rgb - center;
            vec2 chroma = delta.rb - delta.gg;
            vec2 z = chroma / chromaSigma;
            float dy = dot(delta, luma) / dot(sigma, luma);
            float weight = exp2(-2. * dot(z, z) - .25 * dy * dy - .15 * float(x*x + y*y));
            correction += weight * chroma;
            mass += weight;
        }
    }
    Output = vec4(center.rb - center.gg + correction / max(mass, 1e-9), 0., 1.);
}
