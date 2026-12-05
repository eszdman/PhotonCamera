#include "opposed_mean.glsl"
uniform sampler2D Var;
uniform int Level;
out vec4 Output;
void main(){
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec3 variance = max(texelFetch(Var,p,0).rgb/(1024.*exp2(float(Level))),vec3(1e-12));
    Output = vec4(mix(texelFetch(Source,p,0).rgb, opposedMean(p,variance), .5), 1.);
}
