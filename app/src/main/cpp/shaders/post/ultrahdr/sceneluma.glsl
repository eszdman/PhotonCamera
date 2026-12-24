// Ultra HDR scene-luma plane: linear scene luminance sampled from the captured
// post-demosaic buffer, with the exact same mirror / rotate / crop transform
// the stored SDR base went through (coordinate logic mirrors
// addwatermark_rotate.glsl) so the plane is pixel-aligned with the base image.
//
// This is the pre-local-tone-map scene energy: fusion LTM compresses
// highlights below display white inside the rendering chain, so the
// recoverable highlight headroom only exists here. No clamp - scene luminance
// may legitimately reach/exceed 1.0.

uniform sampler2D InputBuffer;
uniform sampler2D GainMap;
uniform int rotate;
uniform bool mirror;
uniform ivec2 cropSize;
uniform ivec2 rawSize;
// Geometry of the final stored SDR plane and of the scene-luma grid.
// A scene-luma output texel averages its entire corresponding SDR-output
// region.
uniform ivec2 uLinFullSize;
uniform ivec2 uLinGridSize;
// Fetches are relative to the input window; mirror and transpose operate
// on the full frame. For a full input the window origin is (0, 0).
uniform ivec2 uInOrigin;
uniform ivec2 uInFull;
// P3 mode applies the same renderer white balance + camera->display matrix
// as Initial, then measures luminance in the display primaries.
uniform int OUTPUT_P3;
uniform mat3 sensorToIntermediate;
uniform mat3 intermediateToDisplay;
uniform vec3 neutralPoint;

out vec4 Output;

#define lum709(x) dot(x, vec3(0.2126, 0.7152, 0.0722))
#define lumP3(x) dot(x, vec3(0.2289746, 0.6917385, 0.0792869))
vec3 displayLinear(vec3 c) {
    return intermediateToDisplay * sensorToIntermediate * (max(c, vec3(0.0)) * neutralPoint);
}
#include <utils/import_interpolation.glsl>

float sceneLumaAt(ivec2 xy, ivec2 texSize) {
    ivec2 srcCoord;
    vec3 c;
    switch (rotate) {
        case 0:
            xy += ivec2(0, (rawSize.y - cropSize.y));
            if (mirror)
                xy.y = texSize.y - xy.y;
            srcCoord = xy;
            c = texelFetch(InputBuffer, srcCoord - uInOrigin, 0).rgb;
            break;
        case 1:
            xy += ivec2((rawSize.y - cropSize.y), 0);
            if (mirror)
                xy.x = cropSize.y - xy.x;
            srcCoord = ivec2(texSize.x - xy.y, xy.x);
            c = texelFetch(InputBuffer, srcCoord - uInOrigin, 0).rgb;
            break;
        case 2:
            if (mirror)
                xy.y = texSize.y - xy.y;
            srcCoord = ivec2(texSize.x - xy.x, texSize.y - xy.y);
            c = texelFetch(InputBuffer, srcCoord - uInOrigin, 0).rgb;
            break;
        case 3:
            if (mirror)
                xy.x = cropSize.y - xy.x;
            srcCoord = ivec2(xy.y, texSize.y - xy.x);
            c = texelFetch(InputBuffer, srcCoord - uInOrigin, 0).rgb;
            break;
        default:
            srcCoord = min(xy, texSize - 1);
            c = texelFetch(InputBuffer, srcCoord - uInOrigin, 0).rgb;
            break;
    }
    // Lens-shading vignetting (must match Initial's luminance correction):
    // tofloat.glsl normalises its GainMap fetch to avg 1 (chromatic only), so
    // the archived post-demosaic buffer still carries the achromatic falloff.
    // Initial restores it via gainsVal = dot(avg_gains) on the SDR path; we
    // must do the same here so L and SDR are on the same flat field before
    // the gainmap ratio and median anchoring.
    vec4 gains = textureBicubicHardware(GainMap, vec2(srcCoord) / vec2(rawSize));
    gains.rgb = vec3(gains.r, (gains.g + gains.b) / 2.0, gains.a);
    float gainsVal = dot(gains.rgb, vec3(1.0 / 3.0));
    return (OUTPUT_P3 == 1 ? lumP3(displayLinear(c)) : lum709(max(c, vec3(0.0)))) * gainsVal;
}

float gridLuma(ivec2 outXY) {
    // Integer boundaries partition [0, uLinFullSize) exactly over the final
    // grid. This handles dimensions not divisible by down without dropping
    // or stretching the final right/bottom source regions.
    ivec2 begin = ivec2(
            vec2(outXY) * vec2(uLinFullSize) / vec2(uLinGridSize));
    ivec2 end = ivec2(
            vec2(outXY + ivec2(1)) * vec2(uLinFullSize) / vec2(uLinGridSize));

    begin = clamp(begin, ivec2(0), uLinFullSize - ivec2(1));
    end = clamp(max(end, begin + ivec2(1)), begin + ivec2(1), uLinFullSize);

    ivec2 texSize = uInFull;
    float sum = 0.0;
    int count = 0;

    for (int y = begin.y; y < end.y; y++) {
        for (int x = begin.x; x < end.x; x++) {
            sum += sceneLumaAt(ivec2(x, y), texSize);
            count++;
        }
    }

    return sum / float(count);
}

void main() {
    // Pack in display order, after the rotation and mirror transforms.
    ivec2 p = ivec2(gl_FragCoord.xy) * ivec2(4, 1);
    Output = vec4(0.0);
    for (int lane = 0; lane < 4; ++lane) {
        if (p.x + lane < uLinGridSize.x) Output[lane] = gridLuma(p + ivec2(lane, 0));
    }
}
