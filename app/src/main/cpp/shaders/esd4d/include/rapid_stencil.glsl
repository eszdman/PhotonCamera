// Union of the 3x3 ring and a six-step ray. Its first pair already
// belongs to the ring: count it only once in both mass and squared mass.
const int pairCount = 9;
ivec2 offsetAt(vec2 axis, int k) {
    const ivec2 ring[4] = ivec2[4](ivec2(1,0),ivec2(0,1),ivec2(1,1),ivec2(-1,1));
    return k<4 ? ring[k] : ivec2(roundEven(axis*float(k-2)));
}

// Four exactly representable 24-bit integers in RGBA32F. X: major axis,
// signed minor slope and two 6-bit confidences. YZW: three 4+4-bit pairs
// each. Quantize before sampling so the cache and both consumers agree.
int encodeGuide(vec2 t, vec2 confidence) {
    bool vertical = abs(t.y)>abs(t.x);
    vec2 u = vertical ? t.yx : t;
    float slope = u.x==0. ? 0. : u.y/u.x;
    ivec2 c = ivec2(roundEven(63.*confidence));
    return (int(roundEven(slope*512.))+512) | (vertical ? 2048 : 0) | (c.x<<12) | (c.y<<18);
}
vec2 decodeAxis(int guide) {
    vec2 t = vec2(1.,float((guide&2047)-512)/512.);
    return (guide&2048)!=0 ? t.yx : t;
}
vec2 decodeConfidence(int guide) {
    return vec2((guide>>12)&63,guide>>18)/63.;
}
int pairCode(ivec4 stencil, int k) {
    return (stencil[1+k/3] >> ((k%3)*8)) & 255;
}
float tapWeight(int code, int side) {
    return float((code >> (4*side)) & 15)/15.;
}

vec4 validSites(ivec2 p) {
    ivec2 raw = 2*p-cfaShift;
    vec4 x = raw.x+vec4(0,1,0,1), y = raw.y+vec4(0,0,1,1);
    vec4 valid = step(vec4(0),x)*step(x,vec4(2*rawHalf.x-1))
               * step(vec4(0),y)*step(y,vec4(2*rawHalf.y-1));
    return valid;
}
