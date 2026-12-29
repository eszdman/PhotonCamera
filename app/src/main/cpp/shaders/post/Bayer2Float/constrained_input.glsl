// The merged CFA is already black-subtracted and normalized, before lens shading or WB.
// Shift by the CFA phase and even part of the crop; pack odd offsets after recovery.
uniform sampler2D InputBuffer;
uniform ivec2 SourceShift;
uniform float Rail;

vec4 sensorQuad(ivec2 p) {
    ivec2 xy = 2*p + SourceShift;
    ivec2 size = textureSize(InputBuffer, 0);
    vec4 v;
    if ((xy.x & 1) == 0 && all(greaterThanEqual(xy, ivec2(0))) && all(lessThan(xy+1, size))) {
        // Two adjacent sites occupy the same packed texel for even x.
        ivec2 q = ivec2(xy.x >> 2, xy.y);
        vec4 top = block_InputBuffer(q);
        vec4 bottom = block_InputBuffer(q + ivec2(0, 1));
        v = (xy.x & 2) == 0 ? vec4(top.xy, bottom.xy) : vec4(top.zw, bottom.zw);
    } else {
        // The zero-border accessor also handles the last partial texel and shifted edges.
        v = vec4(texelFetch(InputBuffer, xy, 0).x,
                 texelFetch(InputBuffer, xy + ivec2(1, 0), 0).x,
                 texelFetch(InputBuffer, xy + ivec2(0, 1), 0).x,
                 texelFetch(InputBuffer, xy + 1, 0).x);
    }
    return max(v, vec4(0.));
}

vec4 readQuad(ivec2 p) {
    return min(sensorQuad(p) / Rail, vec4(1.));
}
