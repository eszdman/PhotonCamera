precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Base;
uniform ivec2 Shift;
uniform ivec2 SupportSize;
uniform vec2 NoiseModel;
uniform vec3 Gain;
uniform float Frames;
uniform int TileCount;
uniform int Columns;
layout(std430,binding=0) buffer Counts { float effective[]; };
layout(std430,binding=1) buffer Tiles { ivec2 origins[]; };
layout(rgba16f,binding=0) writeonly uniform image2D Output;

// Pack the halo into 9 KB of shared storage, including the effective count in alpha.
const int halo=9, pitch=34;
shared uvec2 tilePixels[pitch*pitch];
const int taps[5]=int[5](0,-1,1,-pitch,pitch);
const int offsets[7]=int[7](-8,-4,-1,0,1,4,8);
const float gaussian[5]=float[5](.054488685,.24420134,.40261995,.24420134,.054488685);
float countAt(ivec2 q) {
    q=clamp(q,ivec2(0),SupportSize-1);
    return effective[q.y*SupportSize.x+q.x];
}
vec4 sampleAt(int i) { return vec4(unpackHalf2x16(tilePixels[i].x),unpackHalf2x16(tilePixels[i].y)); }
vec4 filterPixel(ivec2 p, int at) {
    vec4 center=sampleAt(at);
    ivec2 quad=(p+Shift)/2;
    float alpha=0.;
    for(int j=-2;j<=2;++j) for(int i=-2;i<=2;++i)
        alpha+=gaussian[i+2]*gaussian[j+2]*smoothstep(0.,.45,.70-countAt(quad+ivec2(i,j))/Frames);
    if(alpha<1./255.) return texelFetch(Base,p,0);
    vec3 inv=center.a/max(NoiseModel.x*max(center.rgb,0.)*Gain+NoiseModel.y*Gain*Gain,vec3(1e-9));
    vec3 total=center.rgb;
    float mass=1., trustSum=1.;
    for(int j=0;j<7;++j) for(int i=0;i<7;++i) {
        int x=offsets[i],y=offsets[j];
        if(x==0 && y==0) continue;
        int near=at+y*pitch+x;
        float distance=0.;
        for(int k=0;k<5;++k) {
            vec3 diff=sampleAt(near+taps[k]).rgb-sampleAt(at+taps[k]).rgb;
            distance+=dot(diff*diff,inv);
        }
        vec4 neighbor=sampleAt(near);
        float trust=clamp(neighbor.a/center.a,.25,4.);
        float weight=sqrt(trust)*exp(-distance/15.-float(x*x+y*y)/48.);
        total+=weight*neighbor.rgb;
        mass+=weight;
        trustSum+=weight*trust;
    }
    vec3 estimate=total/mass;
    const vec3 luma=vec3(.2126,.7152,.0722);
    float detail=dot(center.rgb-estimate,luma);
    float z=detail*detail/(4.*dot(luma*luma,1./inv));
    float keep=.68/(max(1.,trustSum/mass)*(1.+z*z));
    return vec4(mix(center.rgb,max(estimate+keep*detail,0.),alpha),texelFetch(Base,p,0).a);
}
void main() {
    ivec2 group=ivec2(gl_WorkGroupID.xy);
    int tile=group.y*Columns+group.x;
    if(tile>=TileCount) return;
    ivec2 origin=origins[tile], size=textureSize(Base,0);
    for(int i=int(gl_LocalInvocationIndex);i<pitch*pitch;i+=128) {
        ivec2 q=clamp(origin+ivec2(i%pitch,i/pitch)-halo,ivec2(0),size-1);
        vec3 rgb=texelFetch(Base,q,0).rgb;
        tilePixels[i]=uvec2(packHalf2x16(rgb.rg),packHalf2x16(vec2(rgb.b,countAt((q+Shift)/2))));
    }
    barrier();
    for(int row=0;row<16;row+=8) {
        ivec2 local=ivec2(gl_LocalInvocationID.xy)+ivec2(0,row);
        ivec2 p=origin+local;
        if(all(lessThan(p,size))) imageStore(Output,group*16+local,filterPixel(p,(local.y+halo)*pitch+local.x+halo));
    }
}
