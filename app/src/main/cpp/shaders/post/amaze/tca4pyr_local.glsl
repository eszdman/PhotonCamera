// Use only the already staged Bayer window. Do not let interpolated green
// choose the orientation of a coloured line: it can follow the wrong channel.
vec3 measuredTensor(int i, bool atGreen, out float stepEdge) {
    vec3 j = vec3(0.0);
    vec2 grad = vec2(0.);
    for (int y=-2; y<=2; ++y) {
        for (int x=-2+((y&1)^int(atGreen)); x<=2; x+=2) {
            int k = i+x+y*stride;
            vec2 v = vec2(cfa[k+1]-cfa[k-1],cfa[k+stride]-cfa[k-stride]);
            j += v.xxy*v.xyy;
            grad += v;
        }
        for (int x=-2+((y&1)^int(!atGreen)); x<=2; x+=2) {
            int k = i+x+y*stride;
            float a = cfa[k+stride+1]-cfa[k-stride-1];
            float b = cfa[k+stride-1]-cfa[k-stride+1];
            vec2 v = .46*vec2(a-b,a+b);
            j += v.xxy*v.xyy;
            grad += v;
        }
    }
    stepEdge = dot(grad,grad)/(25.*(j.x+j.z)+.0001);
    return j;
}

// Fit the measured channel against distance along the edge normal. The
// intercept of this weighted quadratic estimates the centre even if the
// nearest same-colour samples fall on different sides of the stroke.
float lineSample(int i, ivec2 phase, int c, vec2 n, float old) {
    vec3 m = vec3(0.), b = vec3(0.);
    vec2 h = vec2(0.);
    int dy = c==1 ? 1 : 2;
    int y0 = c==1 ? -3 : -3+((phase.y+(c>>1)+1)&1);
    for (int y=y0; y<=3; y+=dy) {
        int col = c==1 ? 1-((phase.y+y)&1) : (c>>1);
        for (int x=-3+((phase.x+col+1)&1); x<=3; x+=2) {
            vec2 r = vec2(x,y);
            float d = dot(n,r);
            float w = exp2(-2.65*d*d - .105*dot(r,r));
            vec3 v = w*vec3(1., d, d*d);
            m += v;
            h += v.yz*d*d;
            b += v * max(0.,cfa[i+x+y*stride]);
        }
    }
    vec3 cof = cross(vec3(m.y,m.z+.004,h.x),vec3(m.z,h.x,h.y+.008));
    float z = dot(cof,m);
    float pred = dot(cof,b) / max(z,1e-7);
    return mix(old,max(0.,pred),smoothstep(.0005,.007,z));
}

vec3 localRepair(vec3 rgb, ivec2 local, int i, int ch, bool atGreen, vec2 broad, vec2 power) {
    float dc = dot(broad,broad);
    float q = max(power.x+power.y-dc,0.);
    float moire;
    vec2 hue = fieldHue(local,i,moire);
    float y = light(cfa[i]) - (atGreen ? 0. : hue[ch/2]);
    vec3 candidate = vec3(linearLight(y+hue.x),linearLight(y),linearLight(y+hue.y));
    rgb = mix(rgb,candidate,moire);

    float line = smoothstep(.004,.014,dc) * smoothstep(.005,.014,q) * (1.-moire);
    if (line > .01) {
        float stepEdge;
        vec3 t = measuredTensor(i,atGreen,stepEdge);
        line *= 1.-smoothstep(.24,.48,stepEdge);
        vec2 axis = vec2(t.x-t.z,2.*t.y);
        float len = length(axis);
        float coh = len/(t.x+t.z+.002);
        vec2 n = normalize(axis.x>=0. ? vec2(axis.x+len+1e-9,axis.y) : vec2(axis.y,len-axis.x));
        line *= smoothstep(.65,.90,coh) * smoothstep(.03,.18,min(abs(n.x),abs(n.y)));
        if (line > .01) {
            ivec2 phase = ivec2(i%stride,i/stride)&ivec2(1);
            for(int k=0;k<3;++k) if(k!=ch)
                rgb[k] = mix(rgb[k],lineSample(i,phase,k,n,rgb[k]),line);
        }
    }
    rgb[ch]=cfa[i];
    return rgb;
}
