#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES sTexture;
uniform vec2 resolution;
uniform bool mirror;
// Rounded viewfinder corners (px, 0 = square). Fragments outside the rounded
// rect are dropped so the blurred backdrop beneath the preview shows through.
uniform float uCornerRadius;
// Sharp rect origin in GL surface pixels, so the mask is built in screen space
// (texCoord is rotated by the vertex shader and would stretch the arcs).
uniform vec2 uSharpOrigin;
// Snapshot of the previous camera's rendered frame (the mode/aspect switch
// crossfade): uSnapshotAlpha 1 shows the snapshot, 0 the live preview. It holds
// exactly the sharp rect the capture was taken with, so it is sampled by the
// fragment's position inside the current sharp rect and stays valid across
// surface resizes.
uniform sampler2D sSnapshot;
uniform highp sampler3D sPreviewCube;
uniform bool uUseLut;
uniform float uSnapshotAlpha;
out vec4 Output;
in highp vec2 texCoord;
// Same nonuniform RGB axis as PreviewCube: 0, 4, 16, then 14 equal
// intervals to white. This coordinate depends only on the pixel color.
highp vec3 cubePosition(highp vec3 rgb) {
    highp vec3 x = rgb * 255.0;
    highp vec3 node = min(x * 0.25, min(1.0 + (x - 4.0) / 12.0,
                                      2.0 + (x - 16.0) * (14.0 / 239.0)));
    return (node + 0.5) / 17.0;
}

void main() {
    if (uCornerRadius > 0.0) {
        vec2 halfSize = resolution * 0.5;
        vec2 local = gl_FragCoord.xy - uSharpOrigin;
        vec2 q = abs(local - halfSize) - (halfSize - vec2(uCornerRadius));
        float cornerDist = length(max(q, vec2(0.0)))
                + min(max(q.x, q.y), 0.0) - uCornerRadius;
        if (cornerDist > 0.0)
            discard;
    }
    highp vec2 uv = texCoord.xy;
    if(mirror)
        uv.y = 1.0 - uv.y;
    vec4 center = texture(sTexture, uv);
    vec4 color = center;
    if (uUseLut) color.rgb = texture(sPreviewCube, cubePosition(center.rgb)).rgb;
    if (uSnapshotAlpha > 0.001) {
        // Map the current sharp rect onto the snapshot: the previous capture is
        // stretched into the animating rect while it crossfades away.
        vec2 sharpSize = max(resolution, vec2(1.0));
        vec2 localUv = (gl_FragCoord.xy - uSharpOrigin) / sharpSize;
        color = mix(color, texture(sSnapshot, clamp(localUv, 0.0, 1.0)), uSnapshotAlpha);
    }
#ifdef FOCUS_PEAKING
    // Reuse the live center, not the crossfaded color, in the 3x3 average.
    vec2 d = 2.0 / resolution;
    vec3 sum = texture(sTexture, uv - d).rgb;
    sum += texture(sTexture, uv - vec2(d.x, 0.0)).rgb;
    sum += texture(sTexture, uv + vec2(-d.x, d.y)).rgb;
    sum += texture(sTexture, uv - vec2(0.0, d.y)).rgb;
    sum += center.rgb;
    sum += texture(sTexture, uv + vec2(0.0, d.y)).rgb;
    sum += texture(sTexture, uv + vec2(d.x, -d.y)).rgb;
    sum += texture(sTexture, uv + vec2(d.x, 0.0)).rgb;
    sum += texture(sTexture, uv + d).rgb;
    float diff = dot(abs(center.rgb - sum / 9.0), vec3(0.299, 0.587, 0.114));
    float squared = diff * diff;
    float weight = squared / (0.05 + squared);
    color.rb += vec2(32.0 * diff * weight);
#endif
    Output = color;
}