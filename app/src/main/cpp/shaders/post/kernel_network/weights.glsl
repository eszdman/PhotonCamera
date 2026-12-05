uniform sampler2D Kernels;
uniform vec2 Origin;
uniform vec2 Extent;
out vec4 Output;
void main() {
    vec3 k=texture(Kernels,(4.*gl_FragCoord.xy+Origin)/Extent).rgb;
    vec2 s=clamp(k.xy,.05,3.);
    float yy=s.x*s.x+.25, xx=s.y*s.y+.25, yx=clamp(k.z,-.995,.995)*s.x*s.y;
    vec4 a=exp(-.5*vec4(xx,yy,xx+yy-2.*yx,xx+yy+2.*yx)/max(1e-6,yy*xx-yx*yx));
    Output=a/(1.+2.*dot(a,vec4(1.)));
}
