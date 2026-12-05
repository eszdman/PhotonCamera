precision highp float;
precision highp int;
precision highp sampler2D;
#include "kernel_pyramid_support.glsl"

uniform sampler2D Bands;
uniform sampler2D Base;
uniform sampler2D Low;
uniform sampler2D Context;
uniform vec2 ContextScale;
uniform vec3 SensorGain;
uniform vec2 NoiseModel;
uniform float Strength;
uniform float WeakPrior;
uniform float DetailStrength;
uniform float LocalBandSupport;
#define PATCH_INFO 0
#if PATCH_INFO
layout(rgba16f,binding=0) writeonly uniform image2D Restored;
layout(rgba16f,binding=1) writeonly uniform image2D Info;
#else
out vec4 Output;
#endif
const vec3 luma = vec3(.2126, .7152, .0722);
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
#if PATCH_INFO
    if(any(greaterThanEqual(p, textureSize(Bands,0)))) return;
    vec4 Output;
#endif
    vec2 uv = gl_FragCoord.xy / (2. * vec2(textureSize(Low, 0)));
    vec3 base = texture(Base, uv).rgb;
    vec3 lowRGB = max(texture(Low, uv).rgb, 0.);
    // If x is multiplied by g, its shot term becomes S*g*x and its read term O*g*g.
    vec3 varianceRGB = NoiseModel.x * lowRGB * SensorGain + NoiseModel.y * SensorGain * SensorGain;
    float variance = max(1e-10, dot(vec3(.25, .5, .25), varianceRGB)) * Strength;
    vec3 colorAxis = (base + 2. * sqrt(variance)) / (dot(base, luma) + 2. * sqrt(variance));
    float powerY = 0., powerC = 0.;
    vec3 neighborMean = vec3(0.);
    float neighborMass = 0.;
    vec2 lowPixel = 1. / vec2(textureSize(Low, 0));
    float guide = dot(base, luma);
    for (int j = -1; j <= 1; ++j)
        for (int i = -1; i <= 1; ++i) {
            if (i == 0 && j == 0)
                continue;
            vec3 band = texelFetch(Bands, p + ivec2(i, j), 0).rgb;
            float y = dot(luma, band);
            float delta = dot(texture(Base, uv + .5 * vec2(i, j) * lowPixel).rgb, luma) - guide;
            float match = variance / (variance + 3. * delta * delta);
            neighborMean += match * band;
            neighborMass += match;
            powerY += y * y;
            powerC += dot(band - y * colorAxis, band - y * colorAxis) / 3.;
        }
    // Gradients measured one octave lower supply evidence for coherent detail.
    vec2 offset = .75 / vec2(textureSize(Low, 0));
    vec3 gxRGB = (texture(Low, uv + vec2(offset.x, 0)).rgb - texture(Low, uv - vec2(offset.x, 0)).rgb);
    vec3 gyRGB = (texture(Low, uv + vec2(0, offset.y)).rgb - texture(Low, uv - vec2(0, offset.y)).rgb);
    float gx = dot(gxRGB, luma), gy = dot(gyRGB, luma);
    vec3 cx = gxRGB - colorAxis * gx, cy = gyRGB - colorAxis * gy;
    powerC += .6 * (dot(cx, cx) + dot(cy, cy));
    float gradient = (gx * gx + gy * gy) / 9.;
    float bandPower = powerY / 8.;
    powerY += 56. * gradient;
    float keepY = powerY / (powerY + 8. * variance);

    float evidence = texture(Context, gl_FragCoord.xy * ContextScale).r;
    float support = textureSupport(evidence);
    float brightnessY = dot(lowRGB, luma);
    float relativePower = brightnessY * brightnessY * Strength / (144. * variance);
    float shadowWeight = LocalBandSupport / (1. + relativePower * relativePower);
    support *= 1. - shadowWeight * variance / (bandPower + variance);
    float sensorVariance = max(1e-10, dot(lowRGB, vec3(.25, .5, .25)) * NoiseModel.x + NoiseModel.y);
    float varianceRatio = variance / (Strength * sensorVariance);
    // Adjust the weak-band prior odds for white-balance noise amplification.
    float floorY = WeakPrior / (WeakPrior + (1. - WeakPrior) * varianceRatio * varianceRatio);
    keepY = mix(floorY + (1. - floorY) * keepY, 1., support);
    float keepC = powerC / (powerC + mix(48., 5., support * support) * variance);
    vec3 band = texelFetch(Bands, p, 0).rgb;
    vec3 innovation = band - neighborMean / max(neighborMass, 1e-10);
    float dy = dot(innovation, luma);
    vec3 dc = innovation - dy * colorAxis;
    float risk = (1. - support) * (1. - support) * variance / (variance + 1.5 * gradient);
    float brightness = dot(base, luma);
    // Downsampling reduces noise power at each octave.
    float signalPower = brightness * brightness / (6. * Strength * sensorVariance);
    float lowCounts = 1. / (1. + signalPower * signalPower);
    float fraction = clamp(1. - 1. / varianceRatio, 0., 1.);
    float contribution = mix(fraction, 1., .22 * lowCounts) * risk * neighborMass / 8.;
    keepY *= (powerY + 8. * variance) / (powerY + (8. + 6. * lowCounts) * variance);
    band -= contribution * innovation;
    risk *= 1. - contribution;
    // Remove only the unsupported part of an excursion from its local prediction.
    float tailVariance = 5. * variance / (varianceRatio * varianceRatio);
    float lumaTail = dy * dy / (dy * dy + tailVariance);
    float chromaTail = dot(dc, dc) / (dot(dc, dc) + 4. * tailVariance);
    band -= risk * (colorAxis * dy * lumaTail + dc * chromaTail);
    keepY *= DetailStrength;
    float y = dot(band, luma);
    Output = vec4(max(base + colorAxis * y * keepY * (1. + .015 * gradient / (gradient + variance)) +
                          (band - colorAxis * y) * keepC,
                      0.),
                  1.);
#if PATCH_INFO
    imageStore(Restored,p,Output);
    imageStore(Info,p,vec4(dot(Output.rgb-base,luma),dot(texelFetch(Bands,p,0).rgb,luma),
                           neighborMass/8.,keepY*(1.-contribution-risk*lumaTail)));
#endif
}
