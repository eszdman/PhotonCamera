precision highp float;
precision highp sampler2D;
uniform sampler2D InputBuffer;
// Tiled rendering origin (output coords of this tile's row 0). (0,0) on the
// legacy path: identical.
uniform ivec2 u_tileOrigin;
out vec3 Output;
uniform vec2 C;
uniform vec2 RC;
uniform vec2 GC;
uniform vec2 BC;
void main() {
    ivec2 xy = ivec2(gl_FragCoord.xy);
    vec2 uv = (gl_FragCoord.xy + vec2(u_tileOrigin))/vec2(textureSize(InputBuffer, 0));
    vec2 center = (uv-vec2(C))*abs((uv-vec2(C)));
    vec2 dxyR = center*vec2(RC);
    vec2 dxyG = center*vec2(GC);
    vec2 dxyB = center*vec2(BC);
    Output.r = texture(InputBuffer,clamp(uv+dxyR,0.0,1.0)).r;
    Output.g = texture(InputBuffer,clamp(uv+dxyG,0.0,1.0)).g;
    Output.b = texture(InputBuffer,clamp(uv+dxyB,0.0,1.0)).b;


    /*
    vec4 flowRG = texture(CorrectingFlowRG,vec2(xy.x,xy.y)/vec2(textureSize(InputBuffer, 0)));
    //flowRG*=vec2(textureSize(InputBuffer, 0))/4.0;
    vec2 flowB = flowRG.rg;
    //vec2 flowB = texture(CorrectingFlowB, vec2(xy.x,xy.y)/vec2(textureSize(InputBuffer, 0))).xy;
    //flowB*=vec2(textureSize(InputBuffer, 0))/4.0;
    flowRG*=vec2(textureSize(InputBuffer, 0)).x/4.0;
    flowB*=vec2(textureSize(InputBuffer, 0)).x/4.0;
    float Rc = texelFetch(InputBuffer, (xy+ivec2(flowRG.xy)), 0).r;
    float Gc = texelFetch(InputBuffer, (xy+ivec2(flowRG.ba)), 0).g;
    float Bc = texelFetch(InputBuffer, (xy+ivec2(flowB)), 0).b;*/
    //Output = vec3(Rc,Gc,Bc);
}