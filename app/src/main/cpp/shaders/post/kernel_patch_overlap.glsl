precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Rows;
uniform sampler2D Base;
layout(rgba16f, binding = 0) writeonly uniform image2D OutputImage;
uniform int OriginY;
uniform int OutputY;
uniform int StripHeight;
uniform int PatchHeight;
void main() {
    ivec2 dst = ivec2(gl_GlobalInvocationID.xy);
    if (dst.y >= StripHeight) return;
    dst.y += OutputY;
    if (any(greaterThanEqual(dst, textureSize(OutputImage, 0)))) return;
    vec4 Output;
    ivec2 p = dst - ivec2(0, OriginY), grid = textureSize(Rows, 0) / 2;
    float delta = 0.;
    for (int y = 0; y < 2; ++y)
        for (int x = 0; x < 2; ++x) {
            ivec2 q = p / 2 - ivec2(x, y);
            if (any(lessThan(q, ivec2(0))) || any(greaterThanEqual(q, grid)) || q.y + OriginY / 2 >= PatchHeight)
                continue;
            ivec2 d = p - 2 * q;
            delta += texelFetch(Rows, 2 * q + ivec2(d.y & 1, d.y / 2), 0)[d.x];
        }
    Output = vec4(max(texelFetch(Base, dst, 0).rgb + .25 * delta, 0.), 1.);

    imageStore(OutputImage, dst, Output);
}
