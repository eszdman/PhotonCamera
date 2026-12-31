#include <utils/import_amaze.glsl>
#include <amaze/tca4pyr_light.glsl>
uniform sampler2D u_pair;
uniform ivec2 u_inner;
layout(binding = 0, rgba32f) writeonly uniform image2D img_model;
layout(binding = 1, r32f) writeonly uniform image2D img_confidence; // @post-grid

// One lane per half-resolution fit. Four Gaussian taps and one prefilter
// tap on either side of the 16x8 output require 26x18 quads. Total shared
// storage: 468*8 + 384*8 + 256*36 = 16,032 bytes.
const int fieldW=LW, fieldH=LH;
const int fieldPitch=fieldW+10, fieldRows=fieldH+10;
shared uvec2 field[fieldPitch*fieldRows];
vec4 quadData(int i) { return vec4(unpackHalf2x16(field[i].x),unpackHalf2x16(field[i].y)); }
shared vec4 rowA[fieldW*(fieldRows-2)], rowB[fieldW*(fieldRows-2)];
shared float fastPower[fieldW*(fieldRows-2)];

void loadField(ivec2 base) {
    const float toe = .0004;
    for (int i=int(gl_LocalInvocationIndex);i<fieldPitch*fieldRows;i+=LW*LH) {
        ivec2 q = base/2 + ivec2(i%fieldPitch,i/fieldPitch) - 6;
        // Incomplete groups must still participate in every barrier.
        q=min(q,textureSize(u_pair,0)/ivec2(1,2)-1);
        vec4 r = texelFetch(u_pair,ivec2(q.x,2*q.y),0);
        vec4 b = texelFetch(u_pair,ivec2(q.x,2*q.y+1),0);
        vec4 g = vec4(r.x,r.z,b.x,b.z);
        vec4 gs = sqrt(max(g,0.)+toe)+25.*min(g,0.);
        vec2 d = vec2(light(r.y),light(b.w))-gs.xw;
        float mean = dot(gs,vec4(.25));
        vec4 hi = gs-mean;
        field[i]=uvec2(packHalf2x16(d),packHalf2x16(vec2(mean+.25*(d.x+d.y),.25*dot(hi,hi))));
    }
}

// sigma = 2 quads, truncated at +/-4. Keep the regression moments in FP32.
const float coeff[5] = float[5](.20416369,.18017382,.12383154,.06628225,.02763055);
// Re-centre R/B with opposite phase offsets. Adjacent rows use the
// same middle two horizontal results; one lane emits both filtered quads.
const vec3 leftW=vec3(.09,.34,.18), midW=vec3(.57,.57,.64), rightW=leftW.yxz;
vec3 smoothRow(int j) {
    return leftW*quadData(j-1).xyz+midW*quadData(j).xyz+rightW*quadData(j+1).xyz;
}
const int statStride=fieldPitch-2;
shared uvec2 blurred[statStride*(fieldRows-2)];
void blurField() {
    for(int lane=int(gl_LocalInvocationIndex);lane<statStride*(fieldRows-2)/2;lane+=LW*LH) {
        int i=lane+(lane/statStride)*statStride;
        int j=(i/statStride+1)*fieldPitch+i%statStride+1;
        vec3 a=smoothRow(j-fieldPitch), b=smoothRow(j);
        vec3 c=smoothRow(j+fieldPitch), d=smoothRow(j+2*fieldPitch);
        vec3 v=leftW*a+midW*b+rightW*c;
        vec3 w=leftW*b+midW*c+rightW*d;
        blurred[i]=uvec2(packHalf2x16(v.xy),floatBitsToUint(v.z));
        blurred[i+statStride]=uvec2(packHalf2x16(w.xy),floatBitsToUint(w.z));
    }
}
void rowTap(int s, int j, float w, inout vec4 a, inout vec4 b, inout float hp) {
    vec4 raw=quadData(j);
    uvec2 data=blurred[s];
    vec3 v=vec3(unpackHalf2x16(data.x),uintBitsToFloat(data.y));
    vec2 dc=raw.xy-v.xy;
    hp += w*dot(dc,dc);
    a += w*vec4(v,raw.w);
    b += w*vec4(v*v.z,mix(dot(v.xy,v.xy),dot(raw.xy,raw.xy),.05));
}
#define ROW(d) rowTap(s+d,j+d,coeff[abs(d)],a,b,hp)
void filterField() {
    for(int i=int(gl_LocalInvocationIndex);i<fieldW*(fieldRows-2);i+=LW*LH) {
        int j=(i/fieldW+1)*fieldPitch+i%fieldW+5;
        int s=(i/fieldW)*statStride+i%fieldW+4;
        vec4 a=vec4(0.), b=vec4(0.);
        float hp=0.;
        ROW(-4); ROW(-3); ROW(-2); ROW(-1); ROW(0); ROW(1); ROW(2); ROW(3); ROW(4);
        fastPower[i]=hp;
        rowA[i]=a;
        rowB[i]=b;
    }
}
#undef ROW
#define COL(d) { int j = i+((d)+4)*fieldW; float w=coeff[abs(d)]; hp += w*fastPower[j]; a += w*rowA[j]; b += w*rowB[j]; }
void fitField(out vec4 model,out float conf) {
    int i=int(gl_LocalInvocationIndex);
    vec4 a=vec4(0.), b=vec4(0.);
    float hp=0.;
    COL(-4); COL(-3); COL(-2); COL(-1); COL(0); COL(1); COL(2); COL(3); COL(4);
#undef COL
    vec2 cov = b.xy-a.xy*a.z;
    float var = max(b.z-a.z*a.z,0.);
    vec2 slope = cov/(var+.00002);
    model = vec4(a.xy-slope*a.z,slope);
    float v = max(b.w-dot(a.xy,a.xy),0.);
    float q = max(v-dot(cov,slope),0.);
    float noise = max(1.e-7,.12*(tile.rootToe-.0004));
    float fine = max(0.,hp-1.55*noise);
    float mask = smoothstep(.38,.70,q/(v+1e-7)) * smoothstep(.28,1.,a.w/(q+noise))
               * smoothstep(.38,1.55,fine/(q+noise)) * smoothstep(3.,10.,a.w/noise);
    // Near the sensor limit, slow colour beats can survive the first blur.
    // Require strong green texture and no chroma/luminance correlation.
    float beat = smoothstep(.90,.985,q/(v+noise)) * smoothstep(3.,6.,a.w/(q+noise))
               * smoothstep(.0006,.002,a.w) * smoothstep(.15,.45,fine/(q+noise));
    beat *= 1.-smoothstep(.02,.2,dot(a.xy,a.xy)/(v+noise));
    // Wideband, high-contrast neutral textures can have much more alias
    // energy than a weak stripe. Require variation in both green and hue.
    float texture = smoothstep(.001,.004,a.w)*smoothstep(.6,1.7,a.w/(q+noise))
                  * smoothstep(.39,.8,q/(v+noise))*smoothstep(.25,1.,fine/(q+noise))
                  * (1.-smoothstep(.1,.65,dot(a.xy,a.xy)/(q+noise)));
    conf = max(texture,max(mask,beat)*(1.-smoothstep(.002,.007,v)));
    // A weak absolute offset on dark textured material can still be a
    // pronounced colour. Keep the fine reconstruction when its hue persists.
    float colored = smoothstep(.04,.22,dot(a.xy,a.xy)/(v+.0001));
    conf *= 1.-colored * (1.-smoothstep(.22,.32,a.z))
                   * smoothstep(.0005,.0011,v) * smoothstep(.001,.002,a.w);
}

void main() {
    // Model (0,0) is one quad before the tile interior. loadField also
    // includes the five-quad filter skirt (six quads in total).
    loadField(u_inner+2*ivec2(gl_WorkGroupID.xy)*ivec2(LW,LH));
    barrier();
    blurField();
    barrier();
    filterField();
    barrier();
    ivec2 dst=ivec2(gl_GlobalInvocationID.xy);
    if(any(greaterThanEqual(dst,imageSize(img_model)))) return;
    vec4 model;
    float conf;
    fitField(model,conf);
    imageStore(img_model,dst,model);
    imageStore(img_confidence,dst,vec4(conf));
}
