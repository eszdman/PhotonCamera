// Replay prototype. Linear quad brightness uses the same four raw samples as
// KernelNet's sqrt(brightness) input; linear units keep noise propagation exact.
#define LAYOUT //
LAYOUT
precision highp float;
precision highp sampler2D;
layout(rgba16f, binding=0) uniform highp readonly image2D inTexture;
layout(rgba16f, binding=1) uniform highp readonly image2D diffTexture;
layout(rgba16f, binding=2) uniform highp writeonly image2D outTexture;
uniform sampler2D kernelsMap;
uniform float weight;
uniform float noiseS;
uniform float noiseO;
uniform float exposure;

#define SITE_WEIGHTS 1
#define OUTPUT_WEIGHTS 0
#ifndef KERNEL_ORIGIN
#define KERNEL_ORIGIN ivec2(0)
#endif

void main() {
    ivec2 xy=ivec2(gl_GlobalInvocationID.xy);
    ivec2 size=imageSize(outTexture);
    if (any(greaterThanEqual(xy,size))) return;
    vec4 base=imageLoad(inTexture,xy), candidate=imageLoad(diffTexture,xy);
    vec2 grid=2.0*vec2(textureSize(kernelsMap,0));
    vec2 center=vec2(xy+KERNEL_ORIGIN);
#if SITE_WEIGHTS
    // Preserve the existing KernelNet quad-center mapping. Evaluate that same
    // continuous map at the four physical sites, spaced half a packed pixel.
    vec3 k0=texture(kernelsMap,(center+vec2(-.25,-.25))/grid).xyz;
    vec3 k1=texture(kernelsMap,(center+vec2( .25,-.25))/grid).xyz;
    vec3 k2=texture(kernelsMap,(center+vec2(-.25, .25))/grid).xyz;
    vec3 k3=texture(kernelsMap,(center+vec2( .25, .25))/grid).xyz;
    vec4 dx=vec4(.25,-.25,.25,-.25), dy=vec4(.25,.25,-.25,-.25);
#else
    vec3 k0=texture(kernelsMap,center/grid).xyz;
    vec3 k1=k0,k2=k0,k3=k0;
    vec4 dx=vec4(0),dy=vec4(0);
#endif
    vec4 sy=max(vec4(k0.x,k1.x,k2.x,k3.x),vec4(1e-6));
    vec4 sx=max(vec4(k0.y,k1.y,k2.y,k3.y),vec4(1e-6));
    vec4 rho=clamp(vec4(k0.z,k1.z,k2.z,k3.z),vec4(-.999999),vec4(.999999));
    vec4 det=max(1.-rho*rho,vec4(1e-6));
    vec4 a=1./(sy*sy*det), b=-rho/(sx*sy*det), c=1./(sx*sx*det);
    float meanBrightness=0.;
    for (int j=-5;j<=5;++j) for (int i=-5;i<=5;++i)
        meanBrightness+=dot(imageLoad(inTexture,clamp(xy+ivec2(i,j),ivec2(0),size-1)),vec4(.25));
    meanBrightness/=121.;
    vec4 z=vec4(.001), z2=vec4(.001);
    vec4 absSum=vec4(0),signedSum=vec4(0),energy=vec4(0);
    for (int j=-5;j<=5;++j) {
        vec4 v=float(j)+dy;
        for (int i=-5;i<=5;++i) {
            ivec2 p=clamp(xy+ivec2(i,j),ivec2(0),size-1);
            vec4 u=float(i)+dx;
            vec4 w=exp(-(c*u*u+2.*b*u*v+a*v*v));
            float r=dot(imageLoad(diffTexture,p)-imageLoad(inTexture,p),vec4(.25));
            absSum+=abs(r)*w;signedSum+=r*w;energy+=r*r*w;
            z+=w;z2+=w*w;
        }
    }
    // Var((R+G1+G2+B)/4)=(S*meanBrightness+O)/4 for independent
    // raw sites. The existing merge model approximates resampling correlations.
    float n=max(1./weight-1.,1.);
    float sigma=sqrt(max((noiseS*meanBrightness+noiseO)*.25*(1.+1./n),1e-10));
    vec4 invEff=sqrt(z2)/z;
    vec4 tAbs=(absSum/z-.7978845608*sigma)/(.6027980*sigma*invEff);
    vec4 tSigned=(abs(signedSum)/z-.7978845608*sigma*invEff)/(.6027980*sigma*invEff);
    vec4 tEnergy=(energy/z-sigma*sigma)/(1.41421356*sigma*sigma*invEff);
    vec4 t=max(tAbs,max(tSigned,tEnergy));
    vec4 comb=6.25/(t*t+6.25);
    if (any(greaterThan(candidate,vec4(exposure*.80))) && exposure<.95) comb=vec4(0);
#if OUTPUT_WEIGHTS
    imageStore(outTexture,xy,comb);
#else
    imageStore(outTexture,xy,mix(base,candidate,weight*comb));
#endif
}
