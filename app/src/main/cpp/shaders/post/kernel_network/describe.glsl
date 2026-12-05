#include "features.glsl"
#include "counts.glsl"
uniform sampler2D Weights;
uniform sampler2D Quarter;
uniform vec2 Capture;
uniform vec2 Noise;
uniform vec3 Gains;
layout(rgba16f,binding=0) writeonly uniform image2D Atlas;
layout(rgba16f,binding=1) writeonly uniform image2D Statistics;
shared vec4 samples[8][64];

vec4 noiseStatistics(ivec2 p, ivec2 block) {
    vec2 pixel = 1. / vec2(textureSize(Source, 0));
    vec3 mean = max(texelFetch(Quarter, block, 0).rgb, vec3(0.));
    vec3 variance = Noise.x * mean * Gains + Noise.y * Gains * Gains;
    float count = max(sampleCount(p), 1.);
    vec3 sigma = sqrt(max(variance / count, vec3(1e-12)));
    // Clipping at the black level also reduces high-frequency power.
    // Approximate the standard deviation of a rectified Gaussian there.
    vec3 snr = mean / sigma;
    vec3 observedSigma = sigma * (1. - .42 * exp(-.85 * snr * snr));
    vec3 low = vec3(0.);
    for (int j = -1; j <= 1; j += 2)
        for (int i = -1; i <= 1; i += 2)
            low += texture(Source, (vec2(p) + .5 + .75 * vec2(i,j)) * pixel).rgb;
    vec3 residual = (texelFetch(Source, p, 0).rgb - .25 * low) / observedSigma;
    float energy = min(.5 * (abs(residual.r) + abs(residual.b)), 1.);

    return vec4(sigma, energy);
}

void main() {
    ivec2 row = ivec2(gl_GlobalInvocationID.xy);
    ivec2 q = ivec2(row.x, row.y / 4), grid = textureSize(Weights,0);
    int index = int(gl_LocalInvocationIndex);
    vec4 sum[8];
    for (int i=0; i<8; ++i) sum[i]=vec4(0.);
    for (int x=0; x<4; ++x) {
        ivec2 p=ivec2(4*row.x+x,row.y);
        vec3 delta[4]; vec4 f[3], scales;
        detail(min(p,textureSize(Source,0)-1),delta,f,scales);
        for(int i=0;i<3;++i){sum[i]+=f[i];sum[i+3]+=abs(f[i]);}
        sum[6]+=scales;
        sum[7]+=noiseStatistics(p,q);
    }
    for (int i=0;i<8;++i) samples[i][index]=sum[i];
    barrier();
    if(any(greaterThanEqual(q,grid)))return;
    int lane=row.y&3, first=index-8*lane;
    for(int i=lane;i<8;i+=4) {
        vec4 v=.0625*(samples[i][first]+samples[i][first+8]+samples[i][first+16]+samples[i][first+24]);
        if(i==7) imageStore(Statistics,q,v);
        else imageStore(Atlas,q+ivec2(i%3,i/3)*grid,v);
    }
    if(lane==0) imageStore(Atlas,q+ivec2(1,2)*grid,texelFetch(Weights,q,0));
    if(lane==1) imageStore(Atlas,q+2*grid,vec4(Capture,0.,0.));
}
