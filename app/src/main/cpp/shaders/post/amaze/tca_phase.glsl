// Reuse the encoded CFA, guide and lowpass for all consumers of an R/B site.
// One R/B sample per adjacent pair.
#ifdef TCA4PYR
shared vec2 packedRB[count/2];
shared float lowRB[count/2];
#define SITE(j) vec3(packedRB[(j)>>1],lowRB[(j)>>1])
#else
shared vec3 sampleRB[count];
#define SITE(j) sampleRB[j]
#endif
void stageRB() {
    const int width = stride - 2;
    for (int n = int(gl_LocalInvocationIndex); n < (width / 2) * (LH + 6); n += LW * LH) {
        int y = n / (width / 2) + 1;
        int j = y * stride + 2 * (n % (width / 2)) + 2 - (y & 1);
#ifdef TCA4PYR
        packedRB[j>>1] = vec2(encode(cfa[j]),guide[j]);
        lowRB[j>>1] = low(j);
#else
        sampleRB[j] = vec3(encode(cfa[j]), guide[j], low(j));
#endif
    }
}

struct Accum {
    float mass, d, dd, c, cc, broad, cubic, nearD, nearC;
#ifdef TCA4PYR
    float residualPower;
#endif
};
const Accum zeroAccum = Accum(0.,0.,0.,0.,0.,0.,0.,0.,0.
#ifdef TCA4PYR
    , 0.
#endif
);
void tap(inout Accum a, int j, float spatial, float cubic, bool close,
         float g, float ref, float range2) {
    vec3 s = SITE(j);
    float d = s.x - s.y;
    float w = spatial * (.05 + .95 * (range2 / (range2 + sq(s.y-g))) * (range2 / (range2 + sq(s.z-ref))));
    a.mass += w;
    a.d += w * d;
    a.dd += w * d * d;
    a.c += w * s.x;
    a.cc += w * s.x * s.x;
    a.broad += d;
#ifdef TCA4PYR
    a.residualPower += d*d;
#endif
    a.cubic += cubic * d;
    if (close) { a.nearD += d; a.nearC += s.x; }
}
// Opposite offsets have identical tensor projections. Constant offsets fold
// both the cubic coefficient and the nearest-neighbor membership at compile time.
void opposite(inout Accum a, int center, int x, int y, vec2 steer, float falloff,
              float g, float ref, float range2) {
    int r2 = x*x + y*y;
    float across = dot(steer, vec2(x*x-y*y,2*x*y));
    float spatial = exp2(-falloff * (float(r2) + .55 * across));
    float cubic = cubicWeight(x) * cubicWeight(y);
    int delta = y * stride + x;
    tap(a, center-delta, spatial, cubic, r2<=4, g, ref, range2);
    tap(a, center+delta, spatial, cubic, r2<=4, g, ref, range2);
}
#define PAIR(A,X,Y) opposite(A,center,X,Y,steer,falloff,g,ref,range2)
#define RB(F) ((p.y & 1) == 0 ? vec2(a.F,b.F) : vec2(b.F,a.F))
