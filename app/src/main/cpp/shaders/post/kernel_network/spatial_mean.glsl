vec3 spatialMean(sampler2D plane, ivec2 p, vec3 center, vec3 sigma, int spacing, float bandwidth) {
    vec3 correction = vec3(0.);
    float mass = 1.;
    for (int y = -1; y <= 1; ++y) {
        for (int x = -1; x <= 1; ++x) {
            if (x == 0 && y == 0) continue;
            vec3 delta = texelFetch(plane, p + spacing * ivec2(x, y), 0).rgb - center;
            vec3 z = delta / sigma;
            float weight = exp2(-dot(z, z) / (3. * bandwidth * bandwidth));
            correction += weight * delta;
            mass += weight;
        }
    }
    return center + correction / mass;
}
