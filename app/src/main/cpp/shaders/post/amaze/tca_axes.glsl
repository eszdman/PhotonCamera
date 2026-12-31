#include <utils/import_amaze.glsl>
#include <utils/import_amaze_mirror.glsl>
// Candidate green estimates and directional third-difference residuals.
// In sqrt space the alternating color offset is approximately constant.
// The residual vanishes on both a quadratic ramp and a constant Bayer offset.
layout(binding = 0, rgba16f) writeonly uniform image2D img_axes;
#ifdef TCA4PYR
// Pad the three-pixel skirt to four horizontally to align packed loads.
const int w = LW + 8;
// Packed texture coordinates, unlike logical CFA coordinates in the scalar path.
vec4 readBlock(sampler2D packedCfa, ivec2 p) {
    return texelFetch(packedCfa,ivec2(p.x>>2,p.y),0);
}
#else
const int w = LW + 6;
#endif
const int n = w * (LH + 6);
shared float enc[n];
vec2 axis(int i, int d) {
    float l = enc[i-d], r = enc[i+d];
    float a = l + .5 * (enc[i] - enc[i-2*d]);
    float b = r + .5 * (enc[i] - enc[i+2*d]);
    // Add a scaled sixth difference to the center. The resulting
    // [1,-6,15,12,15,-6,1]/32 is unity on the green phase and sums to
    // zero on the measured color phase. Use the shorter residual for cost.
    float green = .46875 * (l + r) + .03125 * (enc[i-3*d] + enc[i+3*d])
                + .375 * (enc[i] - .5 * (enc[i-2*d] + enc[i+2*d]));
    return vec2(green, abs(a - b));
}
void stageAxes(ivec2 start) {
#ifdef TCA4PYR
    // One uniform decision for the whole group. For unaligned tiles or
    // groups crossing an image edge, mirror each logical CFA site below.
    ivec2 src=start+u_off;
    if ((src.x&3)==0 && all(greaterThanEqual(src,ivec2(0))) &&
        all(lessThanEqual(src+ivec2(w,LH+6),u_insize))) {
        int lane=int(gl_LocalInvocationIndex);
        for (int block=lane; block<n/4; block+=LW*LH) {
            int j=block*4;
            vec4 v=readBlock(u_cfa,src+ivec2(j%w,j/w));
            float root=sqrt(tile.rootToe);
            vec4 e=mix(root+v/(2.*root),sqrt(max(v,0.)+tile.rootToe),greaterThan(v,vec4(0.)));
            enc[j]=e.x; enc[j+1]=e.y; enc[j+2]=e.z; enc[j+3]=e.w;
        }
        return;
    }
#endif
    for (int j = int(gl_LocalInvocationIndex); j < n; j += LW * LH) {
        ivec2 q = mirroredCfa(start + ivec2(j % w, j / w), u_off, u_insize);
#ifdef TCA4PYR
        enc[j] = encode(texelFetch(u_cfa, q, 0).r);
#else
        enc[j] = sqrt(max(texelFetch(u_cfa, q, 0).r, 0.0) + .0004);
#endif
    }
}
void main() {
    ivec2 start=ivec2(gl_WorkGroupID.xy)*ivec2(LW,LH)-ivec2((w-LW)/2,3);
    stageAxes(start);
    barrier();
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(p, u_size))) return;
    int i = (int(gl_LocalInvocationID.y) + 3) * w + int(gl_LocalInvocationID.x) + (w-LW)/2;
    vec2 h = axis(i, 1), v = axis(i, w);
    // A narrow colored line can have strong curvature in only one channel.
    // If green is smooth across both axes, don't copy that curvature into G.
    vec4 nearG = vec4(enc[i-1], enc[i+1], enc[i-w], enc[i+w]);
    vec4 same = vec4(enc[i-2], enc[i+2], enc[i-2*w], enc[i+2*w]);
    float meanG = dot(nearG, vec4(.25));
    vec4 dg = nearG - meanG;
    vec4 farG = vec4(enc[i-3], enc[i+3], enc[i-3*w], enc[i+3*w]) - meanG;
    vec4 other = vec4(enc[i-w-1], enc[i-w+1], enc[i+w-1], enc[i+w+1]);
    other -= dot(other, vec4(.25));
    // Require variation across same-color neighbors, not a center impulse.
    // The opposite color and wider green taps protect achromatic texture.
    vec4 dc = same - dot(same, vec4(.25));
    float activity = dot(dc, dc);
    float texturePower = 5.0 * dot(dg,dg) + 1.5 * dot(farG,farG) + 3.0 * dot(other,other);
    float isolate = smoothstep(.36, .66, activity / (activity + texturePower + .0004));
#ifdef TCA4PYR
    vec2 axes = mix(vec2(h.x,v.x), .5 * (nearG.xz + nearG.yw), isolate);
#else
    vec2 axes = mix(vec2(h.x,v.x), vec2(meanG), isolate);
#endif
    imageStore(img_axes, p, vec4(axes, h.y, v.y));
}
