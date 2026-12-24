#define ESD_LUMA_GUIDE 0
#if ESD_LUMA_GUIDE
#define tvar vec4
#else
#define tvar vec2
#endif

uniform float rotation;
uniform sampler2D InputBuffer;
#define sum(vecin) (vecin.r*0.5+vecin.g*0.5)
#define sum3(vecin) (vecin.r*0.299+vecin.g*0.587+vecin.b*0.114)
#include <utils/import_coords.glsl>
#define TEXSIZE 2
out vec4 Output;

tvar gradientAt(ivec2 xy, ivec2 insizev) {
    vec2 gradient;
    #if TEXSIZE == 2
    vec2 xy2 = vec2(xy)-vec2(insizev)/2.0;
    if(abs(rotation) >= 0.01){
        xy.x = int(xy2.x*cos(rotation)-xy2.y*sin(rotation));
        xy.y = int(xy2.y*sin(rotation)+xy2.y*cos(rotation));
        xy+=insizev/2;
    }
    gradient.r = sum(texelFetch(InputBuffer, mirrorCoords2(xy-ivec2(1,0),insizev),0).rg)-sum(texelFetch(InputBuffer, xy+ivec2(1,0),0).rg);
    gradient.g = sum(texelFetch(InputBuffer, mirrorCoords2(xy-ivec2(0,1),insizev),0).rg)-sum(texelFetch(InputBuffer, xy+ivec2(0,1),0).rg);
    #endif
    #if TEXSIZE == 3
    gradient.r = sum3(texelFetch(InputBuffer, mirrorCoords2(xy-ivec2(1,0),insizev),0).rgb)-sum3(texelFetch(InputBuffer, xy+ivec2(1,0),0).rgb);
    gradient.g = sum3(texelFetch(InputBuffer, mirrorCoords2(xy-ivec2(0,1),insizev),0).rgb)-sum3(texelFetch(InputBuffer, xy+ivec2(0,1),0).rgb);
    #endif
    gradient /= 2.0;
    #if ESD_LUMA_GUIDE
    // Cache the 5x5 binomial luma guide alongside the gradient for all neighboring taps.
    const float binomial[5] = float[5](1.0, 4.0, 6.0, 4.0, 1.0);
    vec3 blurred = vec3(0.0);
    for (int y = -2; y <= 2; ++y)
        for (int x = -2; x <= 2; ++x)
            blurred += texelFetch(InputBuffer, xy + ivec2(x,y), 0).rgb * (binomial[x+2] * binomial[y+2]);
    float guide = dot(blurred, vec3(0.25,0.5,0.25)) / 256.0;
    float high = unpackHalf2x16(packHalf2x16(vec2(guide, 0.0))).x;
    return vec4(gradient, high, guide - high);
    #else
    return gradient;
    #endif
}

void main() {
    ivec2 xy = ivec2(gl_FragCoord.xy);
    ivec2 size = textureSize(InputBuffer, 0);
#if ESD_LUMA_GUIDE
    Output = gradientAt(xy, size);
#else
    // Even x in RG, odd x in BA. Downsampled color guides can have odd widths.
    xy.x *= 2;
    Output.rg = gradientAt(xy, size);
    Output.ba = xy.x + 1 < size.x ? gradientAt(xy + ivec2(1, 0), size) : vec2(0.0);
#endif
}
