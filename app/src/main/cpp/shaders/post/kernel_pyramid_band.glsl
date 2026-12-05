precision highp float;
precision highp int;
precision highp sampler2D;
uniform sampler2D Fine;
uniform sampler2D Low;
out vec4 Output;
void main(){
    ivec2 p=ivec2(gl_FragCoord.xy);
    vec2 uv=gl_FragCoord.xy/(2.*vec2(textureSize(Low,0)));
    Output=vec4(texelFetch(Fine,p,0).rgb-texture(Low,uv).rgb,1.);
}
