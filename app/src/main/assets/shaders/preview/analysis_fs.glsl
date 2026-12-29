#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES sTexture;
uniform bool mirror;
uniform highp vec2 sensorGrid;
out vec4 Output;
in highp vec2 texCoord;
void main() {
    if (sensorGrid.x > 0.0) {
        // Four stratified samples per analysis cell. Each axis visits all
        // four quarters, reducing moiré from slanted edges and narrow lines.
        // Keep camera axes independent of display rotation and mirroring.
        highp vec2 p = gl_FragCoord.xy * sensorGrid;
        highp vec2 a = sensorGrid * vec2(0.125, 0.375);
        highp vec2 b = sensorGrid * vec2(0.375, -0.125);
        Output = 0.25 * (texture(sTexture, p - a) + texture(sTexture, p + a)
                       + texture(sTexture, p - b) + texture(sTexture, p + b));
    } else {
        highp vec2 uv = texCoord;
        if (mirror) uv.y = 1.0 - uv.y;
        Output = texture(sTexture, uv);
    }
}
