uniform sampler2D FineBuffer;

float lumaAt(ivec2 p) {
    vec3 rgb = texelFetch(FineBuffer, p, 0).rgb;
    return dot(rgb, vec3(0.2126, 0.7152, 0.0722));
}

#include "packed_output.glsl"
