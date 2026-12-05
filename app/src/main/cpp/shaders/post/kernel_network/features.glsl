uniform sampler2D Source;
uniform sampler2D Var;
uniform sampler2D A;
uniform sampler2D B;
uniform sampler2D C;
uniform sampler2D D;
void detail(ivec2 p,out vec3 differences[4],out vec4 f[3],out vec4 scales){
    vec3 src=texelFetch(Source,p,0).rgb;
    vec4 v=texelFetch(Var,p,0);
    vec3 sigma=sqrt(max(v.rgb/1024.,vec3(1e-12)));
    scales=vec4(log2(sigma)*.125+1.,v.a);
    vec2 uv=(vec2(p)+.5)/vec2(textureSize(Source,0));
    differences[0]=texelFetch(A,p,0).rgb-src;
    differences[1]=texture(B,uv).rgb-src;
    differences[2]=texture(C,uv).rgb-src;
    differences[3]=texture(D,uv).rgb-src;
    vec3 a=asinh(differences[0]/sigma), b=asinh(differences[1]/sigma);
    vec3 c=asinh(differences[2]/sigma), d=asinh(differences[3]/sigma);
    f[0]=vec4(a,b.r);f[1]=vec4(b.gb,c.rg);f[2]=vec4(c.b,d);
}
