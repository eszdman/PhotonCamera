uniform sampler2D InputBuffer;
uniform vec2 NoiseModel;
layout(rgba16f, binding = 0) writeonly uniform image2D Output;

// A 16x8 group owns 64x8 CFA sites. Round the three-pixel horizontal halo
// up to a whole packed texel: 72x14 floats + 66x10 vec3 (<= 14,592 bytes).
const ivec2 group = ivec2(gl_WorkGroupSize.xy);
const ivec2 tile = group * ivec2(4, 1);
const int pitch = tile.x + 8;
const int featurePitch = tile.x + 2;
shared float raw[pitch * (tile.y + 6)];
shared vec3 feature[featurePitch * (tile.y + 2)];

float median3(float a, float b, float c) {
    return max(min(a,b), min(max(a,b),c));
}
vec3 sort3(float a, float b, float c) {
    return vec3(min(a,min(b,c)), median3(a,b,c), max(a,max(b,c)));
}

void main() {
    ivec2 start = ivec2(gl_WorkGroupID.xy) * tile;
    ivec2 last = textureSize(InputBuffer, 0) - 1;
    int lane = int(gl_LocalInvocationIndex);
    for (int i = lane; i < raw.length() / 4; i += group.x*group.y) {
        ivec2 p = start + ivec2((4*i) % pitch, (4*i) / pitch) - ivec2(4, 3);
        vec4 samples;
        if (p.x >= 0 && p.x + 3 <= last.x && p.y >= 0 && p.y <= last.y) {
            samples = block_InputBuffer(ivec2(p.x >> 2, p.y));
        } else {
            // Replicate each CFA phase independently; never read padding as raw.
            for (int k = 0; k < 4; ++k) {
                ivec2 q = p + ivec2(k, 0);
                ivec2 phase = q & 1;
                q = clamp(q, phase, last - ((last - phase) & 1));
                samples[k] = texelFetch(InputBuffer, q, 0).r;
            }
        }
        for (int k = 0; k < 4; ++k) raw[4*i+k] = samples[k];
    }
    barrier();
    for (int i = lane; i < feature.length(); i += group.x*group.y) {
        ivec2 q = ivec2(i % featurePitch, i / featurePitch);
        ivec2 p = start + q - 1;
        if (any(lessThan(p,ivec2(0))) || any(greaterThan(p,last))) {
            feature[i] = vec3(0.); // Invalid peers provide zero evidence.
            continue;
        }
        int at = (q.y+2)*pitch + q.x+3;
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
    ivec2 local = ivec2(gl_LocalInvocationID.xy) * ivec2(4, 1);
    ivec2 p = start + local;
    if (any(greaterThan(p,last))) return;
    vec4 repaired = vec4(0.);
    for (int k = 0; k < 4 && p.x + k <= last.x; ++k) {
        int index = (local.y+1)*featurePitch+local.x+1+k;
        vec3 f = feature[index];
        float support = 0.;
        float signDetail = f.y >= 0. ? 1. : -1.;
        for (int y = -1; y <= 1; ++y) for (int x = -1; x <= 1; ++x) {
            if (x==0 && y==0) continue;
            support = max(support,signDetail*feature[index+y*featurePitch+x].y);
        }
        float z = min(f.z/(1.+2.*max(support-1.,0.)),1.e8);
        float z2 = z*z;
        float center = raw[(local.y+3)*pitch+local.x+4+k];
        repaired[k] = f.x+(center-f.x)/(1.+z2*z2);
    }
    imageStore(Output, ivec2(gl_GlobalInvocationID.xy), repaired);
}
