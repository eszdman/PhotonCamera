uniform sampler2D Image;
uniform sampler2D Features;
uniform int Spacing;
uniform float Bandwidth;
out vec4 Output;

#include "spatial_mean.glsl"
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec2 uv = gl_FragCoord.xy / vec2(textureSize(Image, 0));
    vec3 center = texelFetch(Image, p, 0).rgb;
    vec3 sigma = max(texture(Features, uv).rgb, vec3(1e-6));
    Output = vec4(spatialMean(Image,p,center,sigma,Spacing,Bandwidth),1.);
}
