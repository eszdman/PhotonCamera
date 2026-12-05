#include "features.glsl"
void localLogits(vec4 features[3], out vec4 logits[3]);
uniform sampler2D Logits;
layout(rgba16f,binding=0) writeonly uniform image2D Output;
void main(){
    ivec2 p=ivec2(gl_GlobalInvocationID.xy), size=textureSize(Source,0);
    if(any(greaterThanEqual(p,size))) return;
    vec2 uv=(vec2(p)+.5)/vec2(size);
    vec3 d[4];vec4 f[3],scales;
    detail(p,d,f,scales);
    vec4 logits[3];
    localLogits(f,logits);
    ivec2 tile=textureSize(Logits,0)/2;
    // Clamp to the logits tile before bilinear sampling its atlas boundary.
    vec2 local=clamp(uv*vec2(tile),vec2(.5),vec2(tile)-.5);
    for(int o=0;o<3;++o){
        logits[o]+=texture(Logits,(local+vec2(o%2,o/2)*vec2(tile))/vec2(2*tile));
    }
    vec2 peak=vec2(-1e20);
    for(int i=0;i<5;++i)peak=max(peak,vec2(logits[i/4][i%4],logits[(i+5)/4][(i+5)%4]));
    vec2 mass=vec2(0.); float lum=0.;vec3 color=vec3(0.);
    for(int i=0;i<5;++i){
        vec2 w=exp(vec2(logits[i/4][i%4],logits[(i+5)/4][(i+5)%4])-peak);
        mass+=w;
        if(i>0){
            float y=dot(d[i-1],vec3(.2126,.7152,.0722));
            lum+=w.x*y;color+=w.y*(d[i-1]-y);
        }
    }
    imageStore(Output,p,vec4(max(texelFetch(Source,p,0).rgb+lum/mass.x+color/mass.y,vec3(0.)),1.));
}
