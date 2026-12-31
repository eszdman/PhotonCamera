#include <amaze/tca4pyr_light.glsl>
// Cache the interpolation neighborhood once per 16x8 group instead of
// fetching four samples of each field independently for every output.
const int fieldW=LW/2+2, fieldH=LH/2+2;
const int coarseW=LW/4+2, coarseH=LH/4+2;
shared vec4 fit[fieldW*fieldH], region[coarseW*coarseH];
shared float confidence[fieldW*fieldH];
void stageFields() {
    int i=int(gl_LocalInvocationIndex);
    ivec2 group=ivec2(gl_WorkGroupID.xy)*ivec2(LW,LH);
    if(i<fieldW*fieldH) {
        ivec2 q=group/2+ivec2(i%fieldW,i/fieldW);
        q=min(q,textureSize(u_model,0)-1);
        fit[i]=texelFetch(u_model,q,0);
        confidence[i]=texelFetch(u_confidence,q,0).x;
    }
    if(i<coarseW*coarseH) {
        ivec2 q=group/4+ivec2(i%coarseW,i/coarseW);
        region[i]=texelFetch(u_region,min(q,textureSize(u_region,0)-1),0);
    }
}

float lumaRow(int j) {
    vec4 v=vec4(cfa[j-2],cfa[j-1],cfa[j+1],cfa[j+2]);
    return dot(sqrt(max(v,0.)+.0004)+25.*min(v,0.),vec4(1.,4.,4.,1.))+6.*light(cfa[j]);
}
vec2 fieldHue(ivec2 local, int i, out float share) {
    ivec2 p = (local+1)/2;
    vec2 t = vec2(.75)-.5*vec2(local&ivec2(1));
    int j = p.y*fieldW+p.x;
    vec4 k = mix(mix(fit[j],fit[j+1],t.x),mix(fit[j+fieldW],fit[j+fieldW+1],t.x),t.y);
    share = mix(mix(confidence[j],confidence[j+1],t.x),
                mix(confidence[j+fieldW],confidence[j+fieldW+1],t.x),t.y);
    ivec2 coord = local + (u_outoff & ivec2(3)) + 2;
    ivec2 cell = coord/4;
    vec2 f = (vec2(coord & ivec2(3))+.5)*.25;
    int s = cell.y*coarseW+cell.x;
    vec4 c = mix(mix(region[s],region[s+1],f.x),mix(region[s+coarseW],region[s+coarseW+1],f.x),f.y);
    // Binomial low-pass the observed mosaic, not its interpolated channels.
    if (max(share,c.z) < .002) { share=0.; return vec2(0.); }
    // Constant offsets avoid indexed loops in the mobile driver. Keep sum order.
    float l=lumaRow(i-2*stride);
    l+=4.*lumaRow(i-stride);
    l+=6.*lumaRow(i);
    l+=4.*lumaRow(i+stride);
    l+=lumaRow(i+2*stride);
    l /= 256.;
    // Don't turn chroma noise into a measured-site luma pattern on bright whites.
    float wide=c.z*(1.-smoothstep(.68,.93,l)*smoothstep(.001,.008,tile.rootToe));
    share=max(share,wide);
    return mix(k.xy+k.zw*l,c.xy,wide);
}
