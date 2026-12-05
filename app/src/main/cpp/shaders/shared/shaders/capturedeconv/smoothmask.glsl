#define PACKED 0
#define LAYOUT //
LAYOUT
precision highp float;
precision highp int;
precision highp sampler2D;
#import capturedeconv_gaussian
uniform sampler2D MaskBuffer;
uniform ivec2 validSize;
layout(rgba16f, binding = 0) writeonly uniform highp image2D OutputBuffer;
#if PACKED
// Each texel holds four horizontally adjacent mask samples. Extend the last
// real lane explicitly: unused mask lanes need not equal the edge pixel.
vec4 maskGroup(ivec2 p) {
    int last = (validSize.x - 1) / 4;
    vec4 v = texelFetch(MaskBuffer, ivec2(clamp(p.x, 0, last), p.y), 0);
    if (p.x < 0) return v.xxxx;
    if (p.x > last) return vec4(v[(validSize.x - 1) % 4]);
    if (p.x == last) {
        int tail = (validSize.x - 1) % 4;
        for (int i = tail + 1; i < 4; ++i) v[i] = v[tail];
    }
    return v;
}

vec4 smoothGroup(ivec2 p) {
    vec4 a = maskGroup(p - ivec2(2, 0)), b = maskGroup(p - ivec2(1, 0));
    vec4 c = maskGroup(p), d = maskGroup(p + ivec2(1, 0)), e = maskGroup(p + ivec2(2, 0));
    vec4 sum = vec4(0.0);
    sum += maskGaussian[6] * vec4(a.zw, b.xy);
    sum += maskGaussian[5] * vec4(a.w, b.xyz);
    sum += maskGaussian[4] * b;
    sum += maskGaussian[3] * vec4(b.yzw, c.x);
    sum += maskGaussian[2] * vec4(b.zw, c.xy);
    sum += maskGaussian[1] * vec4(b.w, c.xyz);
    sum += maskGaussian[0] * c;
    sum += maskGaussian[1] * vec4(c.yzw, d.x);
    sum += maskGaussian[2] * vec4(c.zw, d.xy);
    sum += maskGaussian[3] * vec4(c.w, d.xyz);
    sum += maskGaussian[4] * d;
    sum += maskGaussian[5] * vec4(d.yzw, e.x);
    sum += maskGaussian[6] * vec4(d.zw, e.xy);
    return sum;
}
#else
float sampleMask(ivec2 p) {
    p = clamp(p,ivec2(0),validSize-1);
    return texelFetch(MaskBuffer,p,0).r;
}
float smoothAt(ivec2 p) {
    // Horizontal half of the sigma=2 Gaussian; vertical half is fused with RGB output.
    float sum = 0.0;
    sum += maskGaussian[6] * sampleMask(p + ivec2(-6,0));
    sum += maskGaussian[5] * sampleMask(p + ivec2(-5,0));
    sum += maskGaussian[4] * sampleMask(p + ivec2(-4,0));
    sum += maskGaussian[3] * sampleMask(p + ivec2(-3,0));
    sum += maskGaussian[2] * sampleMask(p + ivec2(-2,0));
    sum += maskGaussian[1] * sampleMask(p + ivec2(-1,0));
    sum += maskGaussian[0] * sampleMask(p + ivec2(0,0));
    sum += maskGaussian[1] * sampleMask(p + ivec2(1,0));
    sum += maskGaussian[2] * sampleMask(p + ivec2(2,0));
    sum += maskGaussian[3] * sampleMask(p + ivec2(3,0));
    sum += maskGaussian[4] * sampleMask(p + ivec2(4,0));
    sum += maskGaussian[5] * sampleMask(p + ivec2(5,0));
    sum += maskGaussian[6] * sampleMask(p + ivec2(6,0));
    return sum;
}
#endif
void main() {
    ivec2 p=ivec2(gl_GlobalInvocationID.xy);
#if PACKED
    ivec2 q=ivec2(p.x*4,p.y);
    if(any(greaterThanEqual(q,validSize))) return;
    imageStore(OutputBuffer,p,smoothGroup(p));
#else
    if(any(greaterThanEqual(p,validSize))) return;
    imageStore(OutputBuffer,p,vec4(smoothAt(p)));
#endif
}
