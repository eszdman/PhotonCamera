precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Source;
out vec4 Output;
void main() {
    vec2 uv=gl_FragCoord.xy*2./vec2(textureSize(Source,0));
    vec2 delta=.75/vec2(textureSize(Source,0));
    Output=.25*(texture(Source,uv+delta)+texture(Source,uv-delta)
            + texture(Source,uv+vec2(delta.x,-delta.y))+texture(Source,uv+vec2(-delta.x,delta.y)));
}
