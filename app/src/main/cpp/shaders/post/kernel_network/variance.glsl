#include "opposed_mean.glsl"
uniform sampler2D Mean;

uniform vec2 Noise;
uniform vec3 Gains;
#include "counts.glsl"
layout(rgba16f,binding=0) writeonly uniform image2D Output;
layout(rgba16f,binding=1) writeonly uniform image2D Neighbor;
void main(){
    ivec2 p=ivec2(gl_FragCoord.xy);
    if(any(greaterThanEqual(p,textureSize(Source,0)))) return;
    vec3 mean=max(texture(Mean,gl_FragCoord.xy/vec2(textureSize(Source,0))).rgb,vec3(0.));
    float n=max(1.,sampleCount(p));
    vec4 v = vec4(max((Noise.x*mean*Gains+Noise.y*Gains*Gains)/n,vec3(1e-12))*1024.,log2(n)*.25);
    imageStore(Output,p,v);
    vec3 rounded = vec3(unpackHalf2x16(packHalf2x16(v.rg)),unpackHalf2x16(packHalf2x16(v.ba)).x);
    imageStore(Neighbor,p,vec4(opposedMean(p,max(rounded/1024.,vec3(1e-12))),1.));
}
