// Measure same-phase variation on the reference grid, in single-frame noise units.
// The running mean becomes a cleaner structure guide as the burst accumulates.
float cfaDetail(ivec2 quad) {
    ivec2 last = warpSize() - 1;
    vec4 center = readRunning(quad);
    vec4 west = readRunning(max(quad - ivec2(1, 0), ivec2(0)));
    vec4 east = readRunning(min(quad + ivec2(1, 0), last));
    vec4 north = readRunning(max(quad - ivec2(0, 1), ivec2(0)));
    vec4 south = readRunning(min(quad + ivec2(0, 1), last));
    vec4 mean = 0.25 * (west + east + north + south);
    vec4 range = max(max(west, east), max(north, south)) - min(min(west, east), min(north, south));
    vec4 contrast = max(range, abs(center - mean));
    vec4 variance = max(mean * cfaNoiseS + cfaNoiseO, vec4(1e-10));
    float contrast2 = dot(contrast * contrast / variance, vec4(0.25));
    // Restore the narrow reconstruction footprint between one and two noise sigmas.
    return smoothstep(1.0, 4.0, contrast2);
}

// Sample the physical Bayer lattice at a fractional reference-to-source warp.
// Store its coverage alongside the normalized sample for the temporal combine.
vec4 gatherCfa(ivec2 quad, vec2 displacement) {
    float detail = cfaDetail(quad);
    vec4 value = vec4(0.0);
    vec4 mass = vec4(0.0);
    for (int lane = 0; lane < 4; ++lane) {
        ivec2 site = ivec2(lane & 1, lane >> 1);
        vec2 sourceRaw = vec2(2 * quad - cfaShift + site) + 2.0 * displacement;
#if CFA_PROJECT_GYRO
        vec3 projected = gyroHomography * vec3(sourceRaw, 1.0);
        sourceRaw = projected.xy / projected.z;
#endif
        bool green = lane == 1 || lane == 2;
        float sigma = mix(green ? 0.95 : 1.2, green ? 0.34 : 0.55, detail);
        float sum = 0.0;
        if (all(greaterThanEqual(sourceRaw, vec2(0))) &&
            all(lessThanEqual(sourceRaw, vec2(2 * rawHalf - 1)))) {
            ivec2 center = ivec2(floor(sourceRaw + 0.5));
            for (int y = -2; y <= 2; ++y) {
                for (int x = -2; x <= 2; ++x) {
                    ivec2 raw = center + ivec2(x, y);
                    if (any(lessThan(raw, ivec2(0))) || any(greaterThanEqual(raw, 2 * rawHalf)))
                        continue;
                    ivec2 packed = raw + cfaShift;
                    int phase = (packed.x & 1) + 2 * (packed.y & 1);
                    if (phase != lane && !(green && (phase == 1 || phase == 2)))
                        continue;
                    vec2 delta = vec2(raw) - sourceRaw;
                    float w = exp(-dot(delta, delta) / (2.0 * sigma * sigma));
                    sum += w * imageLoad(alterTexture, packed / 2)[phase];
                    mass[lane] += w;
                }
            }
        }
        // Coverage mode ignores this value for off-sensor projections.
        value[lane] = mass[lane] > 0.0 ? sum / mass[lane] : imageLoad(baseTexture, quad)[lane] / exposure;
        // Normalize the broader footprint to one frame's worth of support.
        // Integrating the Gaussian over the same-color site density also lets
        // truncated footprints near the sensor boundary contribute less.
        float expectedMass = (green ? 3.14159265 : 1.57079633) * sigma * sigma;
        mass[lane] /= max(expectedMass, 1.0);
    }
    ivec2 size = warpSize();
    int weightIndex = (size.y + quad.y) * size.x + quad.x;
    destination[weightIndex] = uvec2(packHalf2x16(mass.rg), packHalf2x16(mass.ba));
    return value;
}
