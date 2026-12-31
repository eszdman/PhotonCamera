#include "constrained_input.glsl"
#include "constrained_weights.glsl"
uniform sampler2D Field;
uniform sampler2D Region;
uniform sampler2D GainMap;
uniform vec4 WhitePoint;
uniform ivec2 Parity;
layout(rgba16f, binding=4) writeonly uniform image2D Calibrated;

// A burst merge can lower a saturated photosite below 1 (even an entire
// plateau at FP16 0x3bff). Use the sensor margin before WB, not a WB clip.
// Ease in over the preceding 1.2% so tiny differences between CFA sites
// don't switch the entire repair on and off. Never rescale the measurements.
const float clipStart = .975;
vec4 clipped(vec4 v) { return smoothstep(clipStart, .987, v); }

// Only clipped quads enter the learned path. Never reduce a measured site to
// the network estimate, even when the user sets Highlight Clip below one.
vec4 recover(ivec2 p) {
    ivec2 size = textureSize(InputBuffer, 0) / 2;
    vec4 measured = sensorQuad(p);
    vec4 v = min(measured / Rail, vec4(1.));
    vec4 wp = WhitePoint;
    vec4 m = v / wp;
    vec2 uv = (vec2(p) + .5) / (4. * vec2(textureSize(Field, 0)));
    if (any(greaterThan(v, vec4(clipStart)))) {
        vec4 clip = clipped(v);
        float activeQuad = max(max(clip.x, clip.y), max(clip.z, clip.w));
        // Same-phase statistics, computed only for quads with a clipped site.
        vec4 total = vec4(0), sq = vec4(0), votes = vec4(0);
        vec4 adjacent = vec4(0);
        for (int j=-1;j<=1;++j) for (int i=-1;i<=1;++i) {
            ivec2 q = clamp(p+ivec2(i,j),ivec2(0),size-1);
            vec4 z = readQuad(q);
            // Opposite neighbours of Gr (right R, upper B) and Gb (lower R,
            // left B). Reuse the same reads, not an extra demosaic pass.
            if (i == 1 && j == 0) adjacent.x = z.x;
            if (i == 0 && j == 1) adjacent.y = z.x;
            if (i == 0 && j == -1) adjacent.z = z.w;
            if (i == -1 && j == 0) adjacent.w = z.w;
            total += z;
            sq += z*z;
            votes += clipped(z);
        }
        vec4 mean = total/9.0, support = votes/9.0;
        float variance = dot(max(sq/9.0-mean*mean,vec4(0)),vec4(1));
        float smoothArea = 1.0/(1.0+100.0*variance);
        vec4 guide = mix(v,mean,smoothArea);
        vec4 confidence = 1.0-smoothArea*(1.0-support*support);
        vec4 field = texture(Field, uv);
        // Anchor at the strongest WB lower bound. Any surviving channel can guide the others.
        field.xyz /= max(.12, max(field.x, max(field.y, field.z)));
        vec3 level=vec3(guide.x,.5*(guide.y+guide.z),guide.w);
        vec3 point=wp.xyw;
        float white=1./min(point.x,min(point.y,point.z));
        vec3 balanced=level/point/white;
        float anchor=max(max(balanced.x,balanced.y),balanced.z);
        vec3 rise=smoothstep(.80,1.,level);
        vec3 delta=adaptiveColor(vec4(level,point.x),vec4(point.yz,balanced.xy),
                                 vec4(balanced.z,anchor,rise.xy),vec4(rise.z,field.xyz));
        vec3 prediction=white*(anchor+delta);
        vec4 repaired=clamp(prediction.xyyz,m,vec4(white));
        if (wp.y >= max(wp.x,wp.w)) {
            // Green-first sensors: constrain coloured lights and preserve each green phase.
            float blueFirst = smoothstep(.04, .30, field.z - field.y);
            float weak = min(m.x, m.w);
            float limitG = max(1. / wp.y, weak + mix(.35, .06, blueFirst));
            float spectral = 1. - smoothstep(.95, 1.45, weak);
            repaired.yz = mix(repaired.yz, min(repaired.yz, vec2(limitG)), spectral);

            float limitB = max(m.w, m.x + 1.);
            repaired.w = mix(repaired.w, min(repaired.w, limitB), spectral * (1. - blueFirst));

            vec2 redAtG = (v.x + adjacent.xy) * (.5 / wp.x);
            vec2 blueAtG = (v.w + adjacent.zw) * (.5 / wp.w);
            vec2 rbMean = mean.xw / wp.xw;
            float detail = smoothstep(.80, 1.04, weak) * (1. - smoothstep(.18, .48, abs(rbMean.x - rbMean.y)));
            detail *= (1. - smoothstep(.90, clipStart, max(v.x, v.w))) * smoothstep(.0001, .0015, variance);
            repaired.yz = mix(repaired.yz, clamp(.5 * (redAtG + blueAtG), m.yz, vec2(white)), detail);
            // In green-only plateaus with two balanced witnesses use their level as
            // an upper bound for excess G. Never apply it if R or B is clipped.
            float agree = 1.-smoothstep(.38,.73,abs(m.x-m.w));
            float twoWitnesses = (1.-smoothstep(.90,.988,max(v.x,v.w)))*agree;
            twoWitnesses *= smoothstep(.52,.72,weak);
            vec2 ceiling = max(m.yz,mix(vec2(.5*(m.x+m.w)),.5*(redAtG+blueAtG),detail));
            repaired.yz = mix(repaired.yz,min(repaired.yz,ceiling),twoWitnesses);
            // Red + green missing: moderate the green jump at the transition to blue-only.
            // Use a continuous bound with a hue allowance instead of a constant RGB fill.
            float lastB = smoothstep(.06,.27,wp.x-wp.w)*smoothstep(.83,.99,v.x)*smoothstep(.7,.97,m.w);
            vec2 limit = max(m.yz,vec2(.5*(repaired.x+m.w)+.012));
            repaired.yz = mix(repaired.yz,min(repaired.yz,limit),lastB);

            // At a blue-last edge the quad's B can be on the bright side of
            // just one clipped green. Bound that phase by its two adjacent B
            // samples. A flat cyan surface has no directional drop to correct.
            vec2 rim = smoothstep(.10, .46, m.w - m.x) * (1. - smoothstep(.94, 1., v.x))
                     * smoothstep(.16, .48, m.w - blueAtG);
            rim *= smoothstep(.60, .88, v.x) * (1. - smoothstep(.90, clipStart, v.w));
            rim *= smoothstep(.06, .27, wp.x - wp.w) * smoothstep(.90, .985, min(v.y, v.z));
            repaired.yz = mix(repaired.yz, min(repaired.yz, max(m.yz, blueAtG)), rim);
        }
        // In flat regions, suppress isolated rail hits before fading fully spent quads to white.
        vec4 reliability = mix(vec4(1.),smoothstep(.12,1.,support),smoothArea);
        vec4 fitted=mix(m,repaired,confidence*clip*reliability);
        float bottom=min(min(v.x,v.y),min(v.z,v.w));

        // At sharp edges use the red or blue slope in the correct direction for
        // each missing green. Require clipping evidence at both green sites.
        float greenPair = min(clip.y, clip.z);
        vec2 spread = max(vec2(0.),sq.xw / 9. - mean.xw * mean.xw);
        vec2 edge = smoothstep(.008, .040, spread);
        vec2 phaseGuide = greenPair * clip.wx * (1. - smoothstep(.84, .98, v.xw)) * edge;
        vec2 deltaG = phaseGuide.x * (adjacent.xy - v.x) / wp.x
                    + phaseGuide.y * (adjacent.zw - v.w) / wp.w;
        vec2 riseG = clamp(deltaG, vec2(-.85), vec2(.85));
        vec2 strength = smoothstep(.07,.24, abs(deltaG));
        fitted.yz = clamp(fitted.yz + 0.56 * strength * max(riseG,vec2(0.)), m.yz, vec2(white));

        m=mix(fitted,max(m,white*v),clip*smoothstep(.92,1.,bottom));
        // When only one channel hits the rail and both other colours are far
        // below it, do not invent a large discontinuous brightness step.
        vec3 color=vec3(guide.x,.5*(guide.y+guide.z),guide.w);
        vec3 evidence=max(color.yzx,color.zxy);
        vec3 witness=max(balanced.yzx,balanced.zxy);
        vec3 single=(1.-smoothstep(.28,.64,evidence))*(1.-smoothstep(.52,.89,witness/max(balanced,vec3(.001))));
        m=mix(m,min(m,v/wp+vec4(.035)/wp),single.xyyz);
        // The sparse field already measures cases where R and B saturate before G.
        // If the field supports a pink endpoint, do not drive G to the white ceiling.
        float pink=smoothstep(.008,.12,field.w)*smoothstep(.89,.997,min(v.x,v.w));
        float cap=1./wp.y+.12*(white-1./wp.y);
        m.yz=mix(m.yz,min(m.yz,vec2(cap)),pink);
        // Near yellow: if blue has just clipped and red is the last reliable
        // channel, use the stored, softly weighted exposure distribution.
        float edgeFade=smoothstep(.90,1.,bottom);
        if (wp.x < wp.w && wp.w <= min(wp.y, wp.z)) {
            vec4 ctx = texture(Region, uv);
            vec3 reg = ctx.yzw / max(ctx.x, 1e-5);
            float red = reg.x, spent = reg.y, coverage = reg.z;
            float strength = smoothstep(.10, .55, ctx.x) * smoothstep(.72, .90, red);
            strength *= smoothstep(.60, .85, guide.w) * smoothstep(.93, 1., min(guide.y, guide.z));
            strength *= 1. - smoothstep(.055, .15, abs(guide.x - red));
            strength *= (1. - smoothstep(.025, .24, spent)) * smoothstep(0., .16, coverage) * (1. - smoothstep(.52, .95, coverage));
            float headroom = max(0., guide.x / wp.x - 1. / wp.w);
            strength *= smoothstep(0., .26, headroom) * (1. - smoothstep(.982, 1., min(guide.x, guide.w)));
            strength *= 1. - smoothstep(.998, 1., min(v.x, v.w));
            float blue = v.w / wp.w + coverage * coverage * coverage * edgeFade * headroom;
            float green = .87 * guide.x / wp.x + .13 * blue;
            vec4 bridge = max(v / wp, vec4(v.x / wp.x, green, green, min(blue, white)));
            bridge = mix(v / wp, bridge, clip);
            m = mix(m, bridge, activeQuad * strength);
        }
    }
    return max(measured / wp, m * Rail);
}

// Match tofloat.glsl's normalized lens shading at the shifted sensor sites.
vec3 gains(ivec2 xy) {
    vec4 m = texture(GainMap, vec2(xy) / vec2(textureSize(InputBuffer, 0)));
    vec3 rgb = vec3(m.x, .5*(m.y + m.z), m.w);
    return rgb / max(dot(rgb, vec3(1./3.)), 1e-4);
}

vec4 calibrated(ivec2 p) {
    ivec2 xy = 2*p + SourceShift;
    vec4 gain = vec4(gains(xy).r, gains(xy + ivec2(1, 0)).g,
                     gains(xy + ivec2(0, 1)).g, gains(xy + 1).b);
    return recover(p) * gain;
}

void main() {
    ivec2 q = ivec2(gl_GlobalInvocationID.xy);
    ivec2 size = textureSize(InputBuffer, 0);
    ivec2 p = ivec2(2*q.x, q.y - Parity.y);
    ivec2 dst = ivec2(q.x, 2*p.y + Parity.y);
    if (4*q.x >= size.x || dst.y >= size.y) return;
    vec4 a = calibrated(p);
    vec4 b = 4*q.x + 2 < size.x ? calibrated(p + ivec2(1, 0)) : vec4(0.);
    vec4 top = vec4(a.xy, b.xy), bottom = vec4(a.zw, b.zw);
    if (Parity.x != 0) {
        // The packed destination begins with the previous quad's right column.
        vec4 prev = calibrated(p - ivec2(1, 0));
        top = vec4(prev.y, top.xyz);
        bottom = vec4(prev.w, bottom.xyz);
        if (4*q.x + 2 >= size.x) { top.zw = vec2(0.); bottom.zw = vec2(0.); }
    }
    if (dst.y >= 0) imageStore(Calibrated, dst, top);
    if (dst.y + 1 < size.y) imageStore(Calibrated, dst + ivec2(0, 1), bottom);
}
