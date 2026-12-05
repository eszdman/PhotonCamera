//
// Created by eszdman on 21.11.2026.
//

uniform sampler2D InputBuffer;
uniform vec3 exposure;
uniform float binOffset;
uniform int bins;
uniform int samplesPerAxis;
layout(std430,binding=1) buffer Histogram { uint counts[]; };
shared uint localBins[3 * 256];

uvec3 binsAt(ivec2 p) {
    vec3 rgb = texelFetch(InputBuffer, p, 0).rgb;
    return uvec3(clamp(exposure * rgb + binOffset, 0.0, float(bins - 1)));
}

void main() {
    ivec2 size = textureSize(InputBuffer, 0);
    if (samplesPerAxis == 1) {
        ivec2 p = ivec2(gl_GlobalInvocationID.xy) * 3;
        if (any(greaterThanEqual(p, size))) return;
        uvec3 bin = binsAt(p);
        atomicAdd(counts[bin.r], 1u);
        atomicAdd(counts[bins + bin.g], 1u);
        atomicAdd(counts[2 * bins + bin.b], 1u);
        return;
    }

    uint lane = gl_LocalInvocationIndex;
    const uint lanes = gl_WorkGroupSize.x * gl_WorkGroupSize.y;
    uint count = uint(3 * bins);
    for (uint i = lane; i < count; i += lanes) localBins[i] = 0u;
    barrier();

    ivec2 group = ivec2(gl_WorkGroupSize.xy);
    ivec2 origin = ivec2(gl_WorkGroupID.xy) * group * samplesPerAxis + ivec2(gl_LocalInvocationID.xy);
    for (int y = 0; y < samplesPerAxis; ++y) {
        for (int x = 0; x < samplesPerAxis; ++x) {
            ivec2 p = (origin + ivec2(x, y) * group) * 3;
            if (any(greaterThanEqual(p, size))) continue;
            uvec3 bin = binsAt(p);
            atomicAdd(localBins[bin.r], 1u);
            atomicAdd(localBins[bins + bin.g], 1u);
            atomicAdd(localBins[2 * bins + bin.b], 1u);
        }
    }
    barrier();
    for (uint i = lane; i < count; i += lanes) {
        uint hits = localBins[i];
        if (hits != 0u) atomicAdd(counts[i], hits);
    }
}
