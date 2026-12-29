// 3 impulse cleanup, 0 gradients, 1 tensor, 7 guide, 2 line integration,
// 4/5 color, 6 reconstruction.
#define STAGE 0
#define LOCAL_COUNTS 1
uniform sampler2D Source;
uniform sampler2D Guide;
uniform sampler2D Original;
uniform float LumaAlpha;
uniform vec2 NoiseModel;
uniform vec3 SensorGain;
uniform sampler2D Counts;
uniform ivec2 Shift;
out vec4 Output;

// Thresholds are relative to the estimated variance, after burst support.
const float LineProtection = .9;
const vec4 Tensor = vec4(.060,.14,.278,.31);
const vec4 Ray = vec4(.045,15.,.5,18.);
const vec4 Blur = vec4(2.,.6,.18,3.3);
const vec4 Restore = vec4(.50,.70,.35,.18);
const vec4 Wide = vec4(1.5,.09,3.,.15);
const vec4 Spacing = vec4(.85,1.2,4.,9.5);
const vec4 Band = vec4(-.44,1.,.235,.245);
const vec4 Chroma = vec4(-.22,.32,.2,.38);
const vec4 Steer = vec4(.56,.99,.45,.8);
const vec3 Y = vec3(.30,.50,.20);
vec2 uv, px;
vec4 sampleAt(vec2 offset) { return texture(Source,uv+offset*px); }

#if STAGE == 3
float noiseVariance(vec3 signal, ivec2 p) {
    vec3 variance = (NoiseModel.x*max(signal,vec3(0.))+NoiseModel.y*SensorGain)*SensorGain;
#if LOCAL_COUNTS
    return dot(variance,Y)/max(1.,texelFetch(Counts,(p+Shift)/2,0).x);
#else
    return dot(variance,Y);
#endif
}
float peak(vec3 c) { return max(c.r,max(c.g,c.b)); }
const ivec2 axisTap[4] = ivec2[4](ivec2(1,0),ivec2(-1,0),ivec2(0,1),ivec2(0,-1));
#endif

void main(){
    ivec2 p = ivec2(gl_FragCoord.xy);
    px = 1./vec2(textureSize(Source,0));
    uv = gl_FragCoord.xy*px;
    vec4 center = texelFetch(Source,p,0);
#if STAGE == 3
    // AMaZE can spread a hot photosite into a five-pixel cross. Repair it
    // before computing gradients and before saving the detail reference.
    vec3 local = 4.*center.rgb;
    ivec2 q = p;
    vec3 hot = center.rgb;
    for (int i=0;i<4;i++) {
        ivec2 s = p+axisTap[i];
        vec3 tap = texelFetch(Source,s,0).rgb;
        local += tap;
        if (peak(tap)>peak(hot)) { hot=tap; q=s; }
    }
    // Carry sigma with the clean RGB so the guide can hold chroma evidence.
    Output = vec4(center.rgb,sqrt(noiseVariance(.125*local,p)));
    // Estimate background and noise outside the cross, not from the spike.
    vec3 sum = vec3(0.), upper = vec3(-1.e10), lower = vec3(1.e10);
    for (int i=0;i<4;i++) {
        ivec2 d = axisTap[i];
        vec3 a = texelFetch(Source,q+2*d,0).rgb;
        vec3 b = texelFetch(Source,q+d+ivec2(-d.y,d.x),0).rgb;
        sum += a+b;
        upper = max(upper,max(a,b));
        lower = min(lower,min(a,b));
    }
    vec3 base = sum*.125;
    float sigma = sqrt(noiseVariance(base,q)+1.e-15);
    float gap = peak(hot-upper);
    if (gap<=2.*sigma) return;
    vec3 excess = max(hot-base,vec3(0.));
    float strength = peak(excess);
    // Red and blue defects often leave a strong, asymmetric cross in one
    // channel. Green defects appear nearly white with little arm support.
    float neutral = dot(excess,Y)/strength;
    float colored = 1.-smoothstep(.37,.67,neutral);
    float isolated = smoothstep(2.5*sigma,4.5*sigma,gap);
    float spread = peak(upper-lower);
    float allowance = (.10+.20*colored)*strength;
    isolated *= 1.-smoothstep(3.*sigma+allowance,5.*sigma+2.*allowance,spread);
    if (isolated<=0.) return;
    // Directional support distinguishes a continuing line from an isolated
    // site. A resolved light has support in several directions at once.
    vec3 projection = excess/max(dot(excess,excess),1.e-15);
    float strongest = 0., support = 0.;
    for (int i=0;i<4;i++) {
        float arm = dot(texelFetch(Source,q+axisTap[i],0).rgb-base,projection);
        strongest = max(strongest,arm);
        support += arm;
    }
    isolated *= 1.-smoothstep(.38+.34*colored,.64+.29*colored,strongest);
    isolated *= 1.-smoothstep(.12+.28*colored,.26+.34*colored,.25*support);
    float affected = smoothstep(.04,.25,dot(center.rgb-base,projection));
    Output.rgb = mix(center.rgb,base,isolated*affected);
#elif STAGE == 0
    // Overlapping 2x2 averages give one centered gradient per pixel.
    vec3 a = sampleAt(vec2(-.5,-.5)).rgb;
    vec3 b = sampleAt(vec2( .5,-.5)).rgb;
    vec3 c = sampleAt(vec2(-.5, .5)).rgb;
    vec3 d = sampleAt(vec2( .5, .5)).rgb;
    vec2 localGradient = vec2(dot((d-a)+(b-c),Y), dot((d-a)-(b-c),Y));
    vec3 dx = sampleAt(vec2(1.5,0.)).rgb-sampleAt(vec2(-1.5,0.)).rgb;
    vec3 dy = sampleAt(vec2(0.,1.5)).rgb-sampleAt(vec2(0.,-1.5)).rgb;
    vec2 broadGradient = vec2(dot(dx,Y),dot(dy,Y));
    // Reuse the same samples for color changes orthogonal to luminance.
    dx -= broadGradient.x;
    dy -= broadGradient.y;
    float colorEnergy = dot(dx*dx+dy*dy,Y);
    vec2 g = .5*mix(localGradient,broadGradient,.46);
    // Normalize before pooling across different burst support counts. Cap
    // the double-angle tensor without rotating it, and bound color outliers.
    float v = max(center.a*center.a,1.e-15);
    vec3 j = vec3(g.x*g.x-g.y*g.y,2.*g.x*g.y,dot(g,g));
    Output = vec4(j/max(v,j.z/8192.),min(colorEnergy/v,10.));
#elif STAGE == 1
    vec4 sum = vec4(0.);
    for(int i=-2;i<=2;i++) for(int k=-2;k<=2;k++) {
        sum += sampleAt(vec2(k,i)*1.6);
    }
    Output = sum*.04;
#elif STAGE == 7
    // Pool evidence BEFORE taking the axis length or testing confidence:
    // unrelated noise directions cancel, consistent gradients add. Keep
    // the local tensor at strong edges so the broad support cannot steer them.
    float strong = smoothstep(.65,1.75,center.z);
    vec4 tensor = center;
    if (strong<1.) {
        vec4 sum = vec4(0.);
        float mass = 0.;
        for(int i=-2;i<=2;i++) for(int k=-2;k<=2;k++) {
            vec2 d = vec2(k,i);
            // Rotate relative to the first stencil to avoid grid patterns.
            vec4 tap = sampleAt(6.4*d+2.65*vec2(-d.y,d.x));
            float diff = (tap.z-center.z)/(.95+.3*center.z);
            float weight = exp2(-.11*dot(d,d))/(1.+diff*diff);
            sum += weight*tap;
            mass += weight;
        }
        tensor = mix(sum/mass,center,strong);
    }
    vec2 axis = tensor.xy;
    float gap = length(axis);
    float tr = tensor.z;
    // Demosaic noise and achromatic edges can both produce color gradients.
    // Require excess over the luma trace and support in the local footprint.
    float color = max(0.,min(tensor.w-.26-1.05*tr,center.w-.15));
    // Choose the longer column of the tangent projector. Sign is immaterial.
    vec2 t = axis.x>0. ? vec2(-axis.y,gap+axis.x) : vec2(gap-axis.x,-axis.y);
    t /= max(1.e-15,length(t));
    float coherence = gap/max(tr,1.e-15);
    // One soft response instead of multiplying gap and coherence gates.
    // Noise sets the minimum half-response; energy across both directions
    // raises it so a weave is not steered along a random dominant axis.
    float scale = Tensor.x + Tensor.y*tr + .40*max(0.,tr-gap-.36);
    float edge = gap*gap/(gap*gap + scale*scale);
    // The eigenvalue gap has a positive bias in noise. Subtract it only
    // when significant, so a contour is not counted as two-way texture.
    float excess = max(0.,tr-gap*smoothstep(.06,.32,gap)-Tensor.z);
    float textureEnergy = excess*excess/(excess*excess + Tensor.w*Tensor.w);
    edge *= 1.-Steer.z*textureEnergy*(1.-smoothstep(Steer.x,Steer.y,coherence));
    // Attenuate uncertain directions without a cutoff on fading contours.
    edge *= 1.-.52/(1.+100.*edge*edge);
    Output = vec4(t*edge,textureEnergy,color*color);
#else
    vec4 guide = texelFetch(Guide,p,0);
#if STAGE == 6
    vec4 clean = texelFetch(Original,p,0);
    float sigma = clean.a;
    if (sigma<=0.) { Output = vec4(center.rgb,1.); return; }
#else
    float sigma = center.a;
    if (sigma<=0.) { Output = center; return; }
#endif
    vec3 rgb = center.rgb;
    vec3 acc = vec3(0.);
    float mass = 0.;
    float edge = min(length(guide.xy),1.);
#if STAGE == 6
    // Select a wider support only among similar, already averaged colors.
    for(int i=-2;i<=2;i++) for(int k=-2;k<=2;k++) {
        vec2 dir = vec2(k,i);
        vec4 neighbor = sampleAt(Spacing.w*dir);
        vec3 delta = neighbor.rgb-rgb;
        float lum = dot(delta,Y);
        float dist = (dot(delta,delta)+5.*lum*lum)/(sigma*sigma+1.e-15);
        float w = exp2(-Wide.y*dot(dir,dir)-Wide.x*dist-Wide.z*neighbor.a);
        acc += delta*w;
        mass += w;
    }
    vec3 wide = acc/max(mass,1.e-8);
    float support = smoothstep(.65,4.,mass)*(1.-max(.86*edge,guide.z));
    // Center observation competes with the neighborhood for luminance only.
    // Do not favor outliers, or displace a coherent line with a noisy center.
    vec3 local = texture(Original,uv+px*vec2(1.5,1.5)).rgb
               + texture(Original,uv+px*vec2(-1.5,1.5)).rgb
               + texture(Original,uv+px*vec2(1.5,-1.5)).rgb
               + texture(Original,uv-px*1.5).rgb;
    vec3 estimate = rgb+wide*support;
    vec3 original = clean.rgb;
    float y = dot(original-mix(estimate,.25*local,support),Y);
    // In flat areas favor the averaged estimate over a noisy center. Leave
    // the ray and neighborhood range gates intact for faint, narrow lines.
    float rangeK = mix(1.22,.24,smoothstep(0.,.16,max(edge,guide.z)));
    float trust = (Restore.w+Wide.w*guide.z)*(1.-.96*edge)/(1.+rangeK*y*y/(sigma*sigma+1.e-15));
    estimate += y*(trust/(1.+trust));
    // Separate the center from its 3x3 binomial low-pass. Reconstruct the
    // two bands independently: restoring raw center noise is expensive.
    vec3 near = texture(Original,uv+px*.5).rgb
              + texture(Original,uv-px*.5).rgb
              + texture(Original,uv+px*vec2(.5,-.5)).rgb
              + texture(Original,uv+px*vec2(-.5,.5)).rgb;
    vec3 high = original-.25*near;
    vec3 mid = .25*near-estimate;
    float activity = guide.z*(1.-Steer.w*edge);
    vec2 w = mix(Band.xy,Band.zw,guide.z);
    vec2 lum = vec2(dot(high,Y),dot(mid,Y));
    vec2 green = vec2(high.g,mid.g);
    float recover = dot(w,lum)+dot(Chroma.xy,green-lum);
    estimate += activity*recover/(1.+Chroma.z*recover*recover/(sigma*sigma+1.e-15));
    // Recover weak weave from the difference of two low passes, not the
    // noisy center. Fade out on lines and on already resolved texture.
    float contrast = .25*dot(near-local,Y);
    float weak = 1.-guide.z;
    float bandWeight = .54 + .86*guide.z*guide.z;
    float detail = bandWeight*contrast-.21*weak*lum.x;
    detail += .25*weak*dot(.25*local-estimate,Y);
    // A tentative direction should not switch off weak-band recovery.
    estimate += weak*(1.-edge*edge)*detail/(1.+.12*contrast*contrast/(sigma*sigma+1.e-15));
    // A smooth defocus ramp has a coherent tensor too. Test how much of
    // the actual patch can be explained by a plane instead of a thin line.
    vec3 inner = vec3(0.), outer = vec3(0.);
    vec2 slope = vec2(0.), innerSlope = vec2(0.);
    float energy = 0.;
    for(int j=-1;j<=1;j++) for(int i=-1;i<=1;i++) {
        if(i==0 && j==0) continue;
        vec2 d = vec2(i,j);
        vec3 a = sampleAt(2.5*d).rgb-rgb;
        vec3 b = sampleAt(5.5*d).rgb-rgb;
        inner += a;
        outer += b;
        vec2 dl = vec2(dot(a,Y),dot(b,Y));
        innerSlope += d*dl.x;
        slope += d*dot(dl,vec2(2.5,5.5));
        energy += dot(dl,dl);
    }
    // The center has zero delta. Sum x^2 = sum y^2 = 6*(2.5^2+5.5^2).
    float plane = dot(slope,slope)/(17.*219.);
    float mean = dot(inner+outer,Y)/17.;
    float scatter = max(0.,energy/17.-mean*mean-plane);
    float v = sigma*sigma+1.e-15;
    float tol = v+.42*plane;
    float ramp = smoothstep(.08*v,.4*v,plane)*(1.-smoothstep(.05*tol,.13*tol,scatter));
    // A step concentrates its contrast in the inner ring. The projected
    // slope ratio is 1 on a plane (219 / (6*2.5) = 14.6).
    float concentration = 14.6*dot(innerSlope,slope)/max(dot(slope,slope),1.e-15);
    ramp *= 1.-smoothstep(1.20,1.48,concentration);
    // Compensate curvature and reject large color corrections: a smooth
    // luminance gradient may still cross a sharp chromatic boundary.
    vec3 correction = rgb+(inner+.22*(inner-outer))/9.-estimate;
    vec3 chroma = correction-dot(correction,Y);
    ramp *= 1.-smoothstep(.5*v,2.*v,dot(chroma,chroma));
    estimate += ramp*correction;
    // A shallow defocus fit also removes the grain left in nearby flats.
    // Return the binomial mid band, not the noisy center. Fade it out on
    // steep slopes, where demosaicing already preserves more variation.
    float grain = .24*ramp*(1.-smoothstep(4.*v,8.*v,plane));
    estimate += grain*dot(.25*near-estimate,Y);
    // Recover color independently of luma. Favor the binomial low pass for
    // weak patterns; only strong color evidence earns back the center band.
    vec3 color = mix(.25*near,original,guide.a/(guide.a+2.5*2.5))-estimate;
    estimate += (guide.a/(guide.a+.62*.62))*(color-dot(color,Y));
    // Restore only the luma residual, preserving the filtered channel differences.
    estimate += (1.-LumaAlpha)*dot(original-estimate,Y);
    Output = vec4(estimate,1.);
#else
#if STAGE == 2
    // Subpixel line integral without a direction codebook. Use integer steps
    // on the major axis so a vertical line never mixes adjacent columns.
    // In flat areas keep a nonzero sampling radius for the background test.
    float major = max(abs(guide.x),abs(guide.y));
    vec2 t = major > 1.e-5 ? guide.xy/major : vec2(1.,0.);
    vec3 line = vec3(0.);
    vec3 background = vec3(0.);
    float count = 1.;
    for(int k=1;k<=6;k++) {
        vec3 a = sampleAt(float(k)*t).rgb-rgb;
        vec3 b = sampleAt(-float(k)*t).rgb-rgb;
        if (k>=3) background += a+b;
        vec2 dist = vec2(dot(a,a),dot(b,b));
        // Reduce one-sided drift on a ramp, but still allow a corner to stop one ray.
        vec2 w = exp2(-Ray.x*float(k*k)-dist/(1.e-15+Ray.y*sigma*sigma));
        w = mix(w,vec2(min(w.x,w.y)),Ray.z);
        line += w.x*a+w.y*b;
        count += w.x+w.y;
    }
#endif
#if STAGE == 2
    float stepSize=Spacing.x, scale=Ray.w;
    vec3 ring = vec3(0.);
    float energy = 0., nearest = 1.e10;
#elif STAGE == 4
    float stepSize=Spacing.y, scale=Blur.x;
#else
    float stepSize=Spacing.z, scale=Blur.y;
#endif
#if STAGE <= 4
    // Don't drag the small texture footprint into featureless areas or
    // change the spacing of samples along a single coherent line.
    stepSize = mix(STAGE == 2 ? 1.5 : 2.,stepSize,smoothstep(0.,.45,guide.z));
#endif
    for(int i=-1;i<=1;i++) for(int k=-1;k<=1;k++) {
        vec2 dir = vec2(k,i);
        vec3 delta = sampleAt(stepSize*dir).rgb-rgb;
#if STAGE == 2
        float d2 = dot(delta,delta);
        if (i!=0 || k!=0) {
            ring += delta;
            energy += d2;
            nearest = min(nearest,d2);
        }
        float distance = d2/(sigma*sigma*scale+1.e-15);
        float crossEdge = dot(dir,vec2(-guide.y,guide.x));
        float w = exp2(-distance-.42*dot(dir,dir)-5.*crossEdge*crossEdge);
#else
        float lum = dot(delta,Y);
        float distance = (Blur.z*dot(delta,delta)+Blur.w*lum*lum)/(sigma*sigma*scale+1.e-15);
        float w = exp2(-distance-.36*dot(dir,dir));
#endif
        acc += delta*w;
        mass += w;
    }
    vec3 update = acc/max(mass,1.e-8);
#if STAGE == 2
    update = mix(update,line/count,edge);
    float fine = dot(update,Y);
    // On a coherent line, trust the ray rather than restoring center noise.
    update += Chroma.w*guide.z*(fine-update.g);
    update -= Restore.x*guide.z*(1.-LineProtection*edge)*fine;
    // A single bad observation can reject every neighbor, including the ray.
    // Relax the range gate only when the ring agrees with itself but no
    // neighbor agrees with the center. A continuing line supplies a match.
    ring *= .125;
    float shift = dot(ring,ring);
    float scatter = max(0.,.125*energy-shift);
    float v = sigma*sigma + 1.e-15;
    float isolated = smoothstep(4.*v+3.*scatter,14.*v+8.*scatter,shift)
                   * smoothstep(.04,.34,nearest/(shift+v));
    // Real point lights also illuminate the immediate ring. Compare its
    // falloff with the outer ray; avoid classifying bright lights as noise.
    background *= .125;
    isolated *= smoothstep(.32,.56,shift/(dot(background,background)+v));
    isolated *= 1.-smoothstep(400.*v,1200.*v,shift);
    isolated *= 1.-smoothstep(.42,.92,edge);
    if (isolated > 0.) {
        // A spike can raise its own tensor energy. Check for texture beyond
        // that footprint before rejecting a dot in a repeated pattern.
        vec2 r = 6.*px;
        float surround = .25*(texture(Guide,uv+vec2(r.x,0.)).z + texture(Guide,uv-vec2(r.x,0.)).z
                            + texture(Guide,uv+vec2(0.,r.y)).z + texture(Guide,uv-vec2(0.,r.y)).z);
        isolated *= 1.-smoothstep(.18,.65,surround);
        update = mix(update,ring,isolated);
    }
#else
    float detail = max(edge,guide.z);
    // Color is noisier after Bayer interpolation; transverse samples still
    // inform color if their brightness agrees. Keep luma edges stationary.
    float lum = dot(update,Y);
    update = (update-lum) + lum*(1.-Restore.y*detail);
#if STAGE == 4
    // Neighbors with matching luminance on both sides indicate a flat strip
    // beside an edge rather than the actual transition.
    update += Restore.z*detail*lum*smoothstep(3.1,5.3,mass);
#endif
#endif
#if STAGE == 5
    // Reconstruction reads sigma from Original, and detail from this pass.
    Output = vec4(rgb+update,max(edge,guide.z));
#else
    Output = vec4(rgb+update,sigma);
#endif
#endif
#endif
}
