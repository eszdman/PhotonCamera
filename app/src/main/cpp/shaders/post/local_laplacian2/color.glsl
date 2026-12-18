uniform bool preserveLuma;
uniform float chromaGainCap;
uniform float chromaFadeLuma;

vec4 transferColor(vec4 source, float luma, float rebuilt) {
    if (!preserveLuma) {
        const float eps = 1.0 / 4096.0;
        float gain = (rebuilt + eps) / (luma + eps);
        return vec4(max(source.rgb * gain, vec3(0.0)), source.a);
    }

    // Scale chroma about the target gray. The unscaled part of the lift
    // is neutral, including when the source is pure black.
    float target = clamp(rebuilt, 0.0, 1.0);
    float level = max(luma, 0.0);
    float gain = level > 0.0 ? target / level : 1.0;
    float scale = gain <= 1.0 ? gain : mix(1.0, min(gain, chromaGainCap),
                                           smoothstep(0.0, chromaFadeLuma, level));
    vec3 chroma = source.rgb - luma;
    // Compress toward gray just enough to fit all channels in gamut.
    float hi = max(max(chroma.r, chroma.g), chroma.b);
    float lo = min(min(chroma.r, chroma.g), chroma.b);
    if (hi * scale > 1.0 - target) scale = (1.0 - target) / hi;
    if (lo * scale < -target) scale = -target / lo;
    return vec4(clamp(target + chroma * scale, 0.0, 1.0), source.a);
}
