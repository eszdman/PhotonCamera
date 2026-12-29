#if !GYRO_WARP && HALIDE_SAMPLING > 0
// RGBA stores Bayer sites. R/B retain their own color lattices; the two
// greens are sampled together on their physical quincunx lattice.
// Each plane's first real site is also its offset in the padded image.
// Clamp independently so the duplicated padding cannot change CFA colors.
vec2 edgeRB(ivec2 p) {
    return vec2(texelFetch(Source, clamp(p,cfaShift,rawHalf-1+cfaShift), 0).r,
                texelFetch(Source, clamp(p,ivec2(0),rawHalf-1), 0).a);
}

float edgeG1(ivec2 p) {
    ivec2 low=ivec2(0,cfaShift.y);
    return texelFetch(Source, clamp(p,low,rawHalf-1+low), 0).g;
}

float edgeG2(ivec2 p) {
    ivec2 low=ivec2(cfaShift.x,0);
    return texelFetch(Source, clamp(p,low,rawHalf-1+low), 0).b;
}

vec4 cfaTexel(ivec2 p) {
    if (all(greaterThanEqual(p, cfaShift)) && all(lessThan(p, rawHalf)))
        return texelFetch(Source, p, 0);
    vec2 rb=edgeRB(p);
    return vec4(rb.x,edgeG1(p),edgeG2(p),rb.y);
}

vec4 projectionWeights(float f) {
#if HALIDE_SAMPLING == 4
    // Normalized Lanczos-2. Its common sinc factor cancels on normalization.
    // Two trigonometric evaluations cover all four taps; endpoints are exact.
    if (f<=1e-6) return vec4(0,1,0,0);
    if (f>=1.0-1e-6) return vec4(0,0,1,0);
    float sn=sin(0.5*M_PI*f), cs=cos(0.5*M_PI*f);
    vec4 d=vec4(1.0+f,f,1.0-f,2.0-f);
    vec4 w=vec4(-cs,sn,cs,-sn)/(d*d);
    return w/dot(w,vec4(1.0));
#else
    float f2 = f*f, f3 = f2*f;
    // Interpolating Catmull-Rom: exact at integer shifts, sharper than a tent.
    return vec4(-0.5*f + f2 - 0.5*f3, 1.0 - 2.5*f2 + 1.5*f3,
                 0.5*f + 2.0*f2 - 1.5*f3, -0.5*f2 + 0.5*f3);
#endif
}

// Packed greens form one rotated lattice, not two independent color filters.
// u=(rawX+rawY-1)/2, v=(rawX-rawY-1)/2; both coordinates are integral at green.
float greenLatticeTexel(ivec2 uv) {
    ivec2 raw = ivec2(uv.x+uv.y+1,uv.x-uv.y);
    ivec2 quad = ivec2(floor(vec2(raw)*0.5));
    bool first = (raw.x & 1) == 1;
    // Only the selected green's real CFA bounds are needed. Loading all four
    // separately clamped planes here wastes reads at the border.
    ivec2 low = first ? ivec2(0,cfaShift.y) : ivec2(cfaShift.x,0);
    vec4 tap = texelFetch(Source, clamp(quad,low,rawHalf-ivec2(1)+low), 0);
    return first ? tap.g : tap.b;
}

vec2 bilinearGreenObservation(vec2 quad) {
    vec2 p=vec2(quad.x+quad.y,quad.x-quad.y);
    ivec2 lo = ivec2(floor(p));
    vec2 f = fract(p);
    // The second green's v coordinate is one less, so two taps are shared.
    float row0 = mix(greenLatticeTexel(lo+ivec2(0,-1)),greenLatticeTexel(lo+ivec2(1,-1)),f.x);
    float row1 = mix(greenLatticeTexel(lo),greenLatticeTexel(lo+ivec2(1,0)),f.x);
    float row2 = mix(greenLatticeTexel(lo+ivec2(0,1)),greenLatticeTexel(lo+ivec2(1,1)),f.x);
    return vec2(mix(row1,row2,f.y),mix(row0,row1,f.y));
}
// A packed quad contains two consecutive v sites on one green-lattice column.
vec2 greenPairTexel(ivec2 p, bool interior) {
    if (interior) return texelFetch(Source, p, 0).gb;
    return vec2(edgeG1(p),edgeG2(p));
}

vec2 fourTapGreenObservation(vec2 quad, bool bounded) {
    vec2 p=vec2(quad.x+quad.y,quad.x-quad.y);
    ivec2 lo=ivec2(floor(p));
    vec4 wu=projectionWeights(fract(p.x)), wv=projectionWeights(fract(p.y));
    ivec2 center=ivec2(floor(quad));
    bool interior=all(greaterThanEqual(center-ivec2(3),cfaShift))
               && all(lessThan(center+ivec2(3),rawHalf));
    // G2 is one lattice row below G1. Their 20-site footprint occupies just
    // 12 packed quads: each fetch supplies both phases at their actual sites.
    vec4 rows=vec4(0.0);
    float lastRow=0.0;
    vec2 lower=vec2(1e30), upper=vec2(-1e30);
    for (int i=0;i<4;++i) {
        ivec2 uv=lo+ivec2(i-1,-2);
        ivec2 raw=ivec2(uv.x+uv.y+1,uv.x-uv.y);
        ivec2 at=ivec2(floor(vec2(raw)*0.5));
        vec2 a=greenPairTexel(at,interior);
        vec2 b=greenPairTexel(at+ivec2(1,-1),interior);
        vec2 c=greenPairTexel(at+ivec2(2,-2),interior);
        bool first=(raw.x & 1)==1;
        vec4 column=first ? vec4(a.x,b.y,b.x,c.y) : vec4(a.y,a.x,b.y,b.x);
        float last=first ? c.x : c.y;
        rows+=column*wu[i];
        lastRow+=last*wu[i];
        if (bounded && (i==1 || i==2)) {
            lower=min(lower,vec2(min(column.z,column.w),min(column.y,column.z)));
            upper=max(upper,vec2(max(column.z,column.w),max(column.y,column.z)));
        }
    }
    vec2 value=vec2(dot(vec4(rows.yzw,lastRow),wv),dot(rows,wv));
    return bounded ? clamp(value,lower,upper) : value;
}

// The red and blue planes share the same 4 x 4 packed footprint.
// Keep the green lanes as well: sYX denotes row Y, column X.
vec4 cubicInterior(vec2 p, ivec2 lo, vec4 wx, vec4 wy) {
    vec4 s00=texelFetch(Source, lo+ivec2(-1,-1), 0);
    vec4 s01=texelFetch(Source, lo+ivec2(0,-1), 0);
    vec4 s02=texelFetch(Source, lo+ivec2(1,-1), 0);
    vec4 s03=texelFetch(Source, lo+ivec2(2,-1), 0);
    vec2 row0=s00.ra*wx.x+s01.ra*wx.y+s02.ra*wx.z+s03.ra*wx.w;
    vec4 s10=texelFetch(Source, lo+ivec2(-1,0), 0);
    vec4 s11=texelFetch(Source, lo+ivec2(0,0), 0);
    vec4 s12=texelFetch(Source, lo+ivec2(1,0), 0);
    vec4 s13=texelFetch(Source, lo+ivec2(2,0), 0);
    vec2 row1=s10.ra*wx.x+s11.ra*wx.y+s12.ra*wx.z+s13.ra*wx.w;
    vec4 s20=texelFetch(Source, lo+ivec2(-1,1), 0);
    vec4 s21=texelFetch(Source, lo+ivec2(0,1), 0);
    vec4 s22=texelFetch(Source, lo+ivec2(1,1), 0);
    vec4 s23=texelFetch(Source, lo+ivec2(2,1), 0);
    vec2 row2=s20.ra*wx.x+s21.ra*wx.y+s22.ra*wx.z+s23.ra*wx.w;
    vec4 s30=texelFetch(Source, lo+ivec2(-1,2), 0);
    vec4 s31=texelFetch(Source, lo+ivec2(0,2), 0);
    vec4 s32=texelFetch(Source, lo+ivec2(1,2), 0);
    vec4 s33=texelFetch(Source, lo+ivec2(2,2), 0);
    vec2 row3=s30.ra*wx.x+s31.ra*wx.y+s32.ra*wx.z+s33.ra*wx.w;
    vec2 rb=row0*wy.x+row1*wy.y+row2*wy.z+row3*wy.w;
    rb=clamp(rb,min(min(s11.ra,s12.ra),min(s21.ra,s22.ra)),max(max(s11.ra,s12.ra),max(s21.ra,s22.ra)));

    // The green lattice is rotated. floor(u,v) relative to the quad
    // selects one of four 4 x 5 diagonal windows. Eleven of its twelve
    // packed quads are already in the red/blue footprint above.
    vec2 uv=vec2(p.x+p.y,p.x-p.y);
    ivec2 delta=ivec2(floor(uv))-ivec2(lo.x+lo.y,lo.x-lo.y);
    // a..d hold the four u columns in increasing v order, last the fifth row.
    // Only the one site outside the 4 x 4 needs a plane-specific edge clamp.
    vec4 a,b,c,d,last;
    if (all(equal(delta,ivec2(0,-1)))) {
        a=vec4(edgeG1(lo+ivec2(-2,1)),s10.bg,s01.b); last.x=s01.g;
        b=vec4(s20.bg,s11.bg); last.y=s02.b;
        c=vec4(s30.g,s21.bg,s12.b); last.z=s12.g;
        d=vec4(s31.bg,s22.bg); last.w=s13.b;
    } else if (all(equal(delta,ivec2(0,0)))) {
        a=vec4(s10.bg,s01.bg); last.x=edgeG2(lo+ivec2(1,-2));
        b=vec4(s20.g,s11.bg,s02.b); last.y=s02.g;
        c=vec4(s21.bg,s12.bg); last.z=s03.b;
        d=vec4(s31.g,s22.bg,s13.b); last.w=s13.g;
    } else if (all(equal(delta,ivec2(1,-1)))) {
        a=vec4(s20.bg,s11.bg); last.x=s02.b;
        b=vec4(s30.g,s21.bg,s12.b); last.y=s12.g;
        c=vec4(s31.bg,s22.bg); last.z=s13.b;
        d=vec4(edgeG1(lo+ivec2(0,3)),s32.bg,s23.b); last.w=s23.g;
    } else if (all(equal(delta,ivec2(1,0)))) {
        a=vec4(s20.g,s11.bg,s02.b); last.x=s02.g;
        b=vec4(s21.bg,s12.bg); last.y=s03.b;
        c=vec4(s31.g,s22.bg,s13.b); last.z=s13.g;
        d=vec4(s32.bg,s23.bg); last.w=edgeG2(lo+ivec2(3,0));
    } else {
        // A rounded u or v can cross a cell boundary at large coordinates.
        return vec4(rb.x,fourTapGreenObservation(p,true),rb.y);
    }
    vec4 wu=projectionWeights(fract(uv.x)), wv=projectionWeights(fract(uv.y));
    vec4 rows=a*wu.x+b*wu.y+c*wu.z+d*wu.w;
    float lastRow=last.x*wu.x+last.y*wu.y+last.z*wu.z+last.w*wu.w;
    vec2 value=vec2(dot(vec4(rows.yzw,lastRow),wv),dot(rows,wv));
    // Enclosing sites are rows 2-3 for G1 and 1-2 for G2 (zero based).
    vec3 low=min(b.yzw,c.yzw), high=max(b.yzw,c.yzw);
    return vec4(rb.x,clamp(value,min(low.zy,low.yx),max(high.zy,high.yx)),rb.y);
}

vec4 sampleCfa(vec2 p) {
#if HALIDE_SAMPLING == 4
    // At a whole-quad shift both Bayer lattices land on their original sites.
    if (all(equal(p, floor(p)))) return cfaTexel(ivec2(p));
#endif
#if HALIDE_SAMPLING == 1
    vec4 value=cfaTexel(ivec2(floor(p+vec2(0.5))));
    ivec2 green=ivec2(floor(vec2(p.x+p.y,p.x-p.y)+vec2(0.5)));
    value.gb=vec2(greenLatticeTexel(green),greenLatticeTexel(green+ivec2(0,-1)));
    return value;
#else
    ivec2 lo=ivec2(floor(p));
    vec2 f=fract(p);
#if HALIDE_SAMPLING == 2
    vec4 value=mix(mix(cfaTexel(lo),cfaTexel(lo+ivec2(1,0)),f.x),
                   mix(cfaTexel(lo+ivec2(0,1)),cfaTexel(lo+ivec2(1)),f.x),f.y);
    value.gb=bilinearGreenObservation(p);
    return value;
#else
    vec4 wx=projectionWeights(f.x), wy=projectionWeights(f.y);
    if (all(greaterThanEqual(lo-ivec2(1),cfaShift))
            && all(lessThan(lo+ivec2(2),rawHalf)))
        return cubicInterior(p,lo,wx,wy);

    // Incomplete footprint: keep the original tap order and clamp each plane.
    vec2 rb=vec2(0.0);
    for (int j=0;j<4;++j) for (int i=0;i<4;++i)
        rb+=edgeRB(lo+ivec2(i-1,j-1))*wx[i]*wy[j];
    vec2 a=edgeRB(lo),b=edgeRB(lo+ivec2(1,0));
    vec2 c=edgeRB(lo+ivec2(0,1)),d=edgeRB(lo+ivec2(1));
    rb=clamp(rb,min(min(a,b),min(c,d)),max(max(a,b),max(c,d)));
    return vec4(rb.x,fourTapGreenObservation(p,true),rb.y);
#endif
#endif
}

#if CFA_RESIDUAL_FUSION
vec4 baseCfaTexel(ivec2 p) {
    if (all(greaterThanEqual(p, cfaShift)) && all(lessThan(p, rawHalf)))
        return texelFetch(Accumulator, p, 0);
    vec4 value;
    for (int c = 0; c < 4; c++) {
        ivec2 site = ivec2(c % 2, c / 2);
        ivec2 low = (cfaShift - site + ivec2(1)) / 2;
        ivec2 high = (rawHalf * 2 - ivec2(1) + cfaShift - site) / 2;
        value[c] = texelFetch(Accumulator, clamp(p, low, high), 0)[c];
    }
    return value;
}

#if HALIDE_SAMPLING >= 3
// Autocorrelation of the four interpolation taps: the matching local A^T A kernel.
vec4 fourTapNormalWeights(vec4 w) {
    return vec4(dot(w,w),dot(w.xyz,w.yzw),dot(w.xy,w.zw),w.x*w.w);
}

float greenNormalWeight(vec4 nu, vec4 nv, int u, int v) {
    if (abs(u)>3 || abs(v)>3) return 0.0;
    return nu[abs(u)]*nv[abs(v)];
}

vec4 fourTapResidualCandidate(ivec2 xy, vec2 displacement, vec4 base) {
    vec2 p=vec2(xy)+displacement;
    ivec2 lo=ivec2(floor(p));
    vec4 wx=projectionWeights(fract(p.x)), wy=projectionWeights(fract(p.y));
    vec4 observation=vec4(0.0);
    // Keep the interpolation linear so its residual model remains matched.
    // The caller clamps the final reconstructed CFA to the sensor range.
    for (int j=0;j<4;++j) {
        vec4 row=vec4(0.0);
        for (int i=0;i<4;++i) row+=cfaTexel(lo+ivec2(i-1,j-1))*wx[i];
        observation+=row*wy[j];
    }
    observation.gb=fourTapGreenObservation(p,false);
    vec4 nx=fourTapNormalWeights(wx), ny=fourTapNormalWeights(wy);
    vec2 gf=fract(vec2(displacement.x+displacement.y,displacement.x-displacement.y));
    vec4 nu=fourTapNormalWeights(projectionWeights(gf.x));
    vec4 nv=fourTapNormalWeights(projectionWeights(gf.y));
    vec4 sum=vec4(0.0), squares=vec4(0.0), predicted=vec4(0.0);
    // Reuse the confidence taps for the center of the normal operator.
    for (int j=-1;j<=1;++j) for (int i=-1;i<=1;++i) {
        vec4 tap=baseCfaTexel(xy+ivec2(i,j));
        sum+=tap; squares+=tap*tap;
        predicted.ra+=tap.ra*nx[abs(i)]*ny[abs(j)];
        float same=greenNormalWeight(nu,nv,i+j,i-j);
        predicted.g+=tap.g*same+tap.b*greenNormalWeight(nu,nv,i+j,i-j-1);
        predicted.b+=tap.b*same+tap.g*greenNormalWeight(nu,nv,i+j,i-j+1);
    }
    vec4 mean=sum/9.0, variance=max(squares/9.0-mean*mean,vec4(0.0));
    vec4 noiseVariance=max(mean*cfaNoiseS+cfaNoiseO,vec4(0.0));
    float confidence=dot(max(variance-noiseVariance,vec4(0.0)),vec4(0.25))
                     /max(dot(variance,vec4(0.25)),1e-10);
    if (confidence<=0.0) return observation*exposure;
    for (int j=-3;j<=3;++j) for (int i=-3;i<=3;++i) {
        if (abs(i)<=1 && abs(j)<=1) continue;
        vec4 tap=baseCfaTexel(xy+ivec2(i,j));
        predicted.ra+=tap.ra*nx[abs(i)]*ny[abs(j)];
        float same=greenNormalWeight(nu,nv,i+j,i-j);
        predicted.g+=tap.g*same+tap.b*greenNormalWeight(nu,nv,i+j,i-j-1);
        predicted.b+=tap.b*same+tap.g*greenNormalWeight(nu,nv,i+j,i-j+1);
    }
    return observation*exposure+cfaResidualStrength*confidence*(base-predicted);
}
#endif

// Local-translation approximation to a CFA forward/adjoint residual update.
// A bilinear forward warp followed by its adjoint has separable weights
// [f*(1-f), 1-2*f*(1-f), f*(1-f)]. Evaluate this normal operator directly:
// Four source taps + nine base taps, no intermediate warp or extra dispatch.
// Green quincunx sampling uses six source taps and the same nine base taps.
// Strength below one regularizes the inverse: a full update over-amplifies
// near-Nyquist detail/noise when the bilinear observation model is imperfect.
vec4 residualCandidate(ivec2 xy, vec2 displacement, vec4 base) {
#if HALIDE_SAMPLING == 1
    // Nearest-neighbor warp has an identity local normal operator.
    return sampleCfa(vec2(xy)+displacement)*exposure;
#elif HALIDE_SAMPLING >= 3
    return fourTapResidualCandidate(xy,displacement,base);
#else
    vec2 p = vec2(xy) + displacement;
    ivec2 lo = ivec2(floor(p));
    vec2 f = fract(p);
    vec4 observation = mix(mix(cfaTexel(lo), cfaTexel(lo+ivec2(1,0)), f.x),
                           mix(cfaTexel(lo+ivec2(0,1)), cfaTexel(lo+ivec2(1)), f.x), f.y);
    observation.gb = bilinearGreenObservation(p);
    vec2 gf = fract(vec2(displacement.x+displacement.y,displacement.x-displacement.y));
    vec2 gs = gf*(1.0-gf), gc = 1.0-2.0*gs;
    float gCenter = gc.x*gc.y, gAxial = gs.x*gs.y;
    float gU = gs.x*gc.y, gV = gc.x*gs.y;
    vec2 greenPredicted = vec2(0.0);
    vec2 side = f*(1.0-f);
    vec3 wx = vec3(side.x, 1.0-2.0*side.x, side.x);
    vec3 wy = vec3(side.y, 1.0-2.0*side.y, side.y);
    vec4 predicted = vec4(0.0);
    vec4 sum = vec4(0.0), squareSum = vec4(0.0);
    for (int j=-1; j<=1; ++j) {
        vec4 left = baseCfaTexel(xy+ivec2(-1,j));
        vec4 center = baseCfaTexel(xy+ivec2(0,j));
        vec4 right = baseCfaTexel(xy+ivec2(1,j));
        vec4 row = left*wx.x + center*wx.y + right*wx.z;
        predicted += row*wy[j+1];
        // The green-lattice A^T A stencil fits within these existing nine
        // quad reads. Its diagonal neighbors are the opposite green phase.
        if (j == -1) {
            greenPredicted += gAxial*center.gb;
            greenPredicted.x += gU*center.b+gV*right.b;
        } else if (j == 0) {
            greenPredicted += gCenter*center.gb+gAxial*(left.gb+right.gb);
            greenPredicted.x += gU*right.b+gV*center.b;
            greenPredicted.y += gU*left.g+gV*center.g;
        } else {
            greenPredicted += gAxial*center.gb;
            greenPredicted.y += gU*center.g+gV*left.g;
        }
        sum += left+center+right;
        squareSum += left*left+center*center+right*right;
    }
    predicted.gb = greenPredicted;
    vec4 mean = sum/9.0;
    vec4 variance = max(squareSum/9.0-mean*mean, vec4(0.0));
    // Conservative single-frame noise floor: accepted frame count is not
    // available here and scheduled 1/n would underestimate rejected regions.
    // One shared confidence avoids independently changing Bayer color gains.
    vec4 noiseVariance = max(mean*cfaNoiseS+cfaNoiseO, vec4(0.0));
    float signal = dot(max(variance-noiseVariance,vec4(0.0)),vec4(0.25));
    float total = dot(variance,vec4(0.25));
    float confidence = signal/max(total,1e-10);
    return observation*exposure + cfaResidualStrength*confidence*(base-predicted);
#endif
}
#endif
#endif

#if GYRO_WARP

// Match the GPU Bayer-plane prewarp, but sample the original only once.
// Residuals are in the prewarped raw/2 grid: source = H(2*(p+d)+site).
float warpedChannel(ivec2 xy, vec2 motion, ivec2 site, int channel) {
    ivec2 target = 2*xy-cfaShift+site;
    vec2 raw = 2.*(vec2(xy)+motion) + vec2(site-cfaShift);
    vec3 projected = gyroHomography * vec3(raw, 1.0);
    vec2 source = projected.xy/projected.z;
    if (!(abs(projected.z)>=1.e-8 && all(greaterThanEqual(source,vec2(0))) &&
          all(lessThanEqual(source,vec2(2*rawHalf-1))))) {
        // Padded destination lanes do not participate in the quad decision.
        if (any(lessThan(target,ivec2(0))) || any(greaterThanEqual(target,2*rawHalf)))
            return texelFetch(Accumulator,xy,0)[channel];
        return -1.;
    }
    vec2 packedCoord = (source + vec2(cfaShift-site))*0.5;
    ivec2 low = (cfaShift-site+ivec2(1))/2;
    ivec2 high = (rawHalf*2-ivec2(1)+cfaShift-site)/2;
    packedCoord = clamp(packedCoord, vec2(low), vec2(high));
    ivec2 a = ivec2(floor(packedCoord));
    ivec2 b = min(a+ivec2(1), high);
    vec2 f = fract(packedCoord);
    float upper = mix(texelFetch(Source, a, 0)[channel],
                      texelFetch(Source, ivec2(b.x,a.y), 0)[channel],f.x);
    float lower = mix(texelFetch(Source, ivec2(a.x,b.y), 0)[channel],
                      texelFetch(Source, b, 0)[channel],f.x);
    return mix(upper,lower,f.y);
}

vec4 warpedBayer(ivec2 xy, vec2 motion) {
    return vec4(warpedChannel(xy,motion,ivec2(0,0),0), warpedChannel(xy,motion,ivec2(1,0),1),
                warpedChannel(xy,motion,ivec2(0,1),2), warpedChannel(xy,motion,ivec2(1,1),3));
}
#endif

float window(float x){
    return 0.5f - 0.5f * cos(2.f * M_PI * ((0.5f * (x + 0.5f) / float(tileSize))));
}

vec4 windowxy4(ivec2 xy){
    return vec4(window(float(xy.x)) * window(float(xy.y)),
                window(float(xy.x+1)) * window(float(xy.y)),
                window(float(xy.x)) * window(float(xy.y+1)),
                window(float(xy.x+1)) * window(float(xy.y+1)));
}
