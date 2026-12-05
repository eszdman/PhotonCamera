uniform sampler2D Quarter;
uniform sampler2D Energy;
uniform sampler2D Eighth;

uniform sampler2D Network;
uniform sampler2D Wide;
uniform sampler2D Features;
uniform sampler2D Color;

#include "counts.glsl"
layout(rgba16f,binding=0) writeonly uniform image2D Output;
const vec3 luma = vec3(.2126, .7152, .0722);

#include "spatial_mean.glsl"
void main() {
    if(any(greaterThanEqual(ivec2(gl_GlobalInvocationID.xy),textureSize(Network,0)))) return;
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec2 uv = gl_FragCoord.xy / vec2(textureSize(Network, 0));
    vec3 center = texelFetch(Network, p, 0).rgb;
    vec3 sigma = texture(Features, uv).rgb;
    float confidence = smoothstep(.31, .48, texture(Energy, uv).a);
    // The spatial estimate contributes less when the merge already has many samples.
    float effective = max(sampleCount(p), 1.);
    float level = max(dot(texture(Eighth, uv).rgb, luma), 0.);
    float sigmaY = max(dot(sigma, luma), 1e-7);
    float equivalentSamples = mix(19., 10.5, smoothstep(3., 8., level / sigmaY));
    // Keep some of the already denoised center even if very few frames survived.
    float spatialFraction = min(.635, equivalentSamples / (equivalentSamples + effective));
    vec3 wide = spatialMean(Wide, p, texelFetch(Wide, p, 0).rgb, max(sigma,vec3(1e-6)), 8, .85);
    float dy = spatialFraction * (1. - confidence) * dot(vec3(unpackHalf2x16(packHalf2x16(wide.rg)), unpackHalf2x16(packHalf2x16(wide.bb)).x) - center, luma);

    vec2 broad = texture(Color, uv).rg;
    vec3 localMean = texture(Quarter, uv).rgb;
    vec2 scale = max(sigma.rb + sigma.gg, vec2(1e-7));
    vec2 difference = broad - (center.rb - center.gg);
    vec2 z = difference / scale;
    vec2 localZ = (localMean.rb - localMean.gg - broad) / scale;
    float pointError = 2.1 * dot(z, z), patchError = dot(localZ, localZ);
    vec2 dc = difference * (1. - confidence * confidence) /
              (1. + pointError * pointError + 4. * patchError * patchError);
    vec3 colorOffset = vec3(dc.x, 0., dc.y);

    // Use a fixed sRGB slope as a visibility proxy in camera-linear space.
    // Sub-code-value noise needs very little redistribution before the tone nodes.
    float codeSigma = 255. * (1.055 / 2.4) * pow(max(level, .0031308), 1./2.4 - 1.) * sigmaY;
    float amount = smoothstep(1.3, 2.2, codeSigma);
    imageStore(Output,ivec2(gl_GlobalInvocationID.xy),vec4(max(center + amount * (dy + colorOffset - dot(colorOffset, luma)), 0.), 1.));
}
