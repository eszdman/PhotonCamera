//
// Created by eszdman on 24.11.2026.
//

vec4 postSample(sampler2D image, vec2 uv) {
    vec2 size = vec2(textureSize(image, 0));
    vec2 p = uv * size - 0.5;
    vec2 f = fract(p);
    // Gather at the footprint center so sampler coordinate rounding cannot
    // select an adjacent quad. Clamp-to-edge handles the four border taps.
    vec4 taps = textureGather(image, (floor(p) + 1.0) / size, 0);
    float value = mix(mix(taps.w, taps.z, f.x), mix(taps.x, taps.y, f.x), f.y);
    return vec4(value, 0, 0, 1);
}
