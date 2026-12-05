precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D InputBuffer;
uniform vec2 NoiseModel;
layout(rgba16f, binding = 0) writeonly uniform image2D Output;

// Stage same-CFA samples and the neighboring sites' signed detail in one dispatch.
const ivec2 group = ivec2(gl_WorkGroupSize.xy);
const int pitch = group.x + 6;
const int featurePitch = group.x + 2;
shared float raw[pitch * (group.y + 6)];
shared vec3 feature[featurePitch * (group.y + 2)];

float median3(float a, float b, float c) {
    return max(min(a,b), min(max(a,b),c));
}
vec3 sort3(float a, float b, float c) {
    return vec3(min(a,min(b,c)), median3(a,b,c), max(a,max(b,c)));
}

void main() {
    ivec2 start = ivec2(gl_WorkGroupID.xy) * group;
    ivec2 last = textureSize(InputBuffer, 0) - 1;
    int lane = int(gl_LocalInvocationIndex);
    for (int i = lane; i < raw.length(); i += group.x*group.y) {
        ivec2 p = start + ivec2(i % pitch, i / pitch) - 3;
        // Replicate borders independently on each CFA phase for the median.
        ivec2 phase = p & 1;
        p = clamp(p, phase, last - ((last - phase) & 1));
        raw[i] = texelFetch(InputBuffer, p, 0).r;
    }
    barrier();
    for (int i = lane; i < feature.length(); i += group.x*group.y) {
        ivec2 q = ivec2(i % featurePitch, i / featurePitch);
        ivec2 p = start + q - 1;
        if (any(lessThan(p,ivec2(0))) || any(greaterThan(p,last))) {
            feature[i] = vec3(0.); // Invalid peers provide zero evidence.
            continue;
        }
        int at = (q.y+2)*pitch + q.x+2;
        float center = raw[at];
        vec3 a = sort3(raw[at-2*pitch-2],raw[at-2*pitch],raw[at-2*pitch+2]);
        vec3 b = sort3(raw[at-2],center,raw[at+2]);
        vec3 c = sort3(raw[at+2*pitch-2],raw[at+2*pitch],raw[at+2*pitch+2]);
        float median = median3(max(a.x,max(b.x,c.x)), median3(a.y,b.y,c.y), min(a.z,min(b.z,c.z)));
        float lo = min(min(a.x,c.x), min(raw[at-2],raw[at+2]));
        float hi = max(max(a.z,c.z), max(raw[at-2],raw[at+2]));
        if (any(lessThan(p,ivec2(2))) || any(greaterThan(p,last-2))) {
            // Reflected extrema exclude the center. At the boundary reflection
            // only duplicates valid neighbors, so use each valid neighbor once.
            lo = 1.e20; hi = -lo;
            for (int y = -2; y <= 2; y += 2) for (int x = -2; x <= 2; x += 2) {
                ivec2 n = p + ivec2(x,y);
                if ((x==0 && y==0) || any(lessThan(n,ivec2(0))) || any(greaterThan(n,last))) continue;
                float v = raw[at + y*pitch + x];
                lo = min(lo,v); hi = max(hi,v);
            }
        }
        float sigma = sqrt(max(NoiseModel.x*median + NoiseModel.y, 1.e-12));
        float contrast = max(hi-lo-3.*sigma,0.);
        float detail = (center-median)/(sigma+.3*contrast+1.e-8);
        float excess = abs(center-clamp(center,lo,hi))/(2.*sigma+.35*contrast+1.e-8);
        feature[i] = vec3(median,detail,excess);
    }
    barrier();
    ivec2 local = ivec2(gl_LocalInvocationID.xy);
    ivec2 p = start + local;
    if (any(greaterThan(p,last))) return;
    int index = (local.y+1)*featurePitch+local.x+1;
    vec3 f = feature[index];
    float support = 0.;
    float signDetail = f.y >= 0. ? 1. : -1.;
    for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x) {
        if (x==0 && y==0) continue;
        support = max(support,signDetail*feature[index+y*featurePitch+x].y);
    }
    float z = min(f.z/(1.+2.*max(support-1.,0.)),1.e8);
    float z2 = z*z;
    float center = raw[(local.y+3)*pitch+local.x+3];
    imageStore(Output,p,vec4(f.x+(center-f.x)/(1.+z2*z2)));
}
