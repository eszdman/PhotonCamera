// Field: two separable 7x7 box passes. Region: one separable sigma-9 Gaussian.
#define REGION 0
uniform ivec2 Delta;
uniform sampler2D Field;
layout(rgba16f, binding=1) writeonly uniform image2D FieldOut;
#if REGION
uniform sampler2D Region;
layout(rgba16f, binding=3) writeonly uniform image2D RegionOut;
#endif

void main() {
    ivec2 p = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(p, textureSize(Field, 0)))) return;
    vec4 field = vec4(0.);
    for (int i = -3; i <= 3; ++i) field += texelFetch(Field, p + i*Delta, 0);
    imageStore(FieldOut, p, field / 7.);
#if REGION
    const float k[19] = float[19](
        4.616057500e-02, 4.587651044e-02, 4.503476247e-02, 4.366603494e-02,
        4.181941226e-02, 3.955946863e-02, 3.696249798e-02, 3.411226347e-02,
        3.109553829e-02, 2.799780481e-02, 2.489936166e-02, 2.187211439e-02,
        1.897718012e-02, 1.626338437e-02, 1.376665756e-02, 1.151024178e-02,
        9.505582042e-03, 7.753741462e-03, 6.247154437e-03);
    vec4 region = vec4(0.);
    for (int i = -18; i <= 18; ++i) region += k[abs(i)] * texelFetch(Region, p + i*Delta, 0);
    imageStore(RegionOut, p, region);
#endif
}
