uniform sampler2D Source;
uniform sampler2D Weights;
vec3 opposedMean(ivec2 p, vec3 variance) {
    vec2 uv = (vec2(p)+.5) / vec2(textureSize(Source,0));
    const ivec2 dirs[4] = ivec2[4](ivec2(0,1),ivec2(1,0),ivec2(1,1),ivec2(-1,1));
    vec4 kernel=texture(Weights,uv);
    vec3 sum=vec3(0.); float mass=0.;
    for(int i=0;i<4;++i){
        vec3 a=texelFetch(Source,p+dirs[i],0).rgb, b=texelFetch(Source,p-dirs[i],0).rgb;
        float w=kernel[i]/(1.+dot((a-b)*(a-b)/variance,vec3(1./24.)));
        mass+=w;sum+=w*(a+b)*.5;
    }
    return sum/max(mass,1e-12);
}
