precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D InputBuffer;
uniform vec2 NoiseModel;
layout(rgba16f, binding = 0) writeonly uniform image2D Output;
const ivec2 group = ivec2(gl_WorkGroupSize.xy);
const int pitch = group.x + 6;
shared vec3 tile[pitch * (group.y + 6)];

void order(inout vec3 a, inout vec3 b) {
    vec3 lower = min(a,b);
    b = max(a,b);
    a = lower;
}

void main() {
    ivec2 origin = ivec2(gl_WorkGroupID.xy) * group - 3;
    ivec2 last = textureSize(InputBuffer, 0) - 1;
    for (int i = int(gl_LocalInvocationIndex); i < tile.length(); i += group.x * group.y) {
        ivec2 q = clamp(origin + ivec2(i % pitch, i / pitch), ivec2(0), last);
        tile[i] = texelFetch(InputBuffer, q, 0).rgb;
    }
    barrier();
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThan(p,last))) return;
    int at = (int(gl_LocalInvocationID.y) + 3) * pitch + int(gl_LocalInvocationID.x) + 3;
    vec3 center = tile[at];
    vec3 ranks[8] = vec3[8](tile[at-2*pitch-2], tile[at-2*pitch], tile[at-2*pitch+2],
                            tile[at-2], tile[at+2], tile[at+2*pitch-2], tile[at+2*pitch], tile[at+2*pitch+2]);
    // Fixed compare-exchange network gives the two middle order statistics per channel.
    order(ranks[0],ranks[2]); order(ranks[1],ranks[3]); order(ranks[4],ranks[6]); order(ranks[5],ranks[7]);
    order(ranks[0],ranks[4]); order(ranks[1],ranks[5]); order(ranks[2],ranks[6]); order(ranks[3],ranks[7]);
    order(ranks[0],ranks[1]); order(ranks[2],ranks[3]); order(ranks[4],ranks[5]); order(ranks[6],ranks[7]);
    order(ranks[2],ranks[4]); order(ranks[3],ranks[5]);
    order(ranks[1],ranks[4]); order(ranks[3],ranks[6]);
    order(ranks[1],ranks[2]); order(ranks[3],ranks[4]); order(ranks[5],ranks[6]);
    vec3 median = 0.5 * (ranks[3] + ranks[4]);
    vec3 sigma = sqrt(max(NoiseModel.x * max(median, 0.) + NoiseModel.y, 1.e-12));
    // Estimate the plausible range from outside a 3x3 defect footprint.
    // This excludes the suspect center from both the range and the predictor.
    vec3 low = vec3(1.e20), high = -low;
    for (int y = -3; y <= 3; ++y) {
        for (int x = -3; x <= 3; ++x) {
            if (max(abs(x), abs(y)) != 3) continue;
            vec3 sampleRGB = tile[at + y*pitch + x];
            low = min(low, sampleRGB);
            high = max(high, sampleRGB);
        }
    }
    vec3 change = center - median;
    float smallest = min(change.r, min(change.g, change.b));
    float largest = max(change.r, max(change.g, change.b));
    // Same-sign, similar RGB departures are common in real luminance detail.
    float agreement = clamp(smallest * largest / max(dot(change, change) / 3., 1.e-9), 0., 1.);
    vec3 contrast = max(high - low - 4. * sigma, 0.);
    vec3 excess = abs(center - clamp(center, low, high));
    vec3 z = excess / (1.5 * sigma + (0.3 + 3. * agreement) * contrast + 1.e-7);
    vec3 z2 = z*z;
    vec3 keep = 1. / (1. + z2*z2);
    imageStore(Output,p,vec4(mix(median, center, keep), 1.));
}
