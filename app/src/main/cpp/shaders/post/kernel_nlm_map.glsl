// KernelNet predicts row/column standard deviations and their correlation.
// Interpolate precision matrices so adjacent tilted ellipses remain positive definite.
vec3 precisionAt(ivec2 p, ivec2 last) {
    vec3 k = texelFetch(KernelsMap, clamp(p, ivec2(0), last), 0).rgb;
    vec2 s = max(k.xy, vec2(1e-4));
    float rho = clamp(k.z, -0.9999, 0.9999);
    return vec3(1.0/(s.x*s.x), -rho/(s.x*s.y), 1.0/(s.y*s.y)) / (1.0-rho*rho);
}

vec3 kernelPrecision(vec2 center) {
    ivec2 grid = textureSize(KernelsMap, 0);
    vec2 pos = (center + MapOrigin) * (vec2(grid) / MapExtent) - 0.5;
    ivec2 base = ivec2(floor(pos));
    vec2 f = fract(pos);
    ivec2 last = grid - 1;
    return mix(mix(precisionAt(base, last), precisionAt(base + ivec2(1,0), last), f.x),
               mix(precisionAt(base + ivec2(0,1), last), precisionAt(base + 1, last), f.x), f.y);
}
