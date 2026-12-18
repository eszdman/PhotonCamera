uniform sampler2D InputBuffer;
out float Output;

void main() {
    vec3 rgb = texelFetch(InputBuffer, ivec2(gl_FragCoord.xy), 0).rgb;
    Output = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
}
