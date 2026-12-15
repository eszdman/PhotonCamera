#include <utils/import_amaze.glsl>
// AMaZE pass 14: fancy chroma smoothing (C++ lines 1426-1435)
uniform sampler2D u_gd3;   // rgbgreen'', D0, D1

// Chroma differences live in even columns. One invocation covers one
// Bayer pair; only its red/blue site needs the diagonal interpolation.
const int TW = LW + 4;
const int TH = LH + 8;
shared vec2 differences[TW * TH];
ivec2 tileOrigin() { return ivec2(gl_WorkGroupID.xy) * ivec2(LW, LH) - ivec2(2, 4); }
int indexOf(ivec2 q) {
    ivec2 local = ivec2(q.x >> 1, q.y) - tileOrigin();
    return local.y * TW + local.x;
}
float D0(ivec2 q) { return differences[indexOf(q)].x; }
float D1(ivec2 q) { return differences[indexOf(q)].y; }

void load_tile() {
    for (int i = int(gl_LocalInvocationIndex); i < TW * TH; i += LW * LH) {
        ivec2 cell = tileOrigin() + ivec2(i % TW, i / TW);
        ivec2 q = clamp(ivec2(2 * cell.x, cell.y), ivec2(0), u_size - 1);
        differences[i] = texelFetch(u_gd3, q, 0).gb;
    }
    barrier();
}

layout(binding = 0, rgba16f) writeonly uniform image2D img_out;
void emit(ivec2 p, vec4 v) { imageStore(img_out, p, v); }
void main() {
    load_tile();
    ivec2 p = ivec2(gl_GlobalInvocationID.xy) * ivec2(2, 1);
    if (p.x >= u_size.x || p.y >= u_size.y) return;
    ivec2 next = p + ivec2(1, 0);
    emit(next, vec4(texelFetch(u_gd3, next, 0).gbr, 0.0));
    vec4 base = texelFetch(u_gd3, p, 0);
    vec4 o = vec4(base.g, base.b, base.r, 0.0);
    ivec2 s = ivec2(site_x(p), p.y);
    if (!inside(s, 14)) { emit(p, o); return; }
    bool cb = FC(s.y, s.x) == 2;   // c = 0 at B sites (smooth D0), c = 1 at R sites (smooth D1)
#define DC(q) (cb ? D0(q) : D1(q))
    float wtnw = 1.0 / (EPS + abs(DC(s + ivec2(-1, -1)) - DC(s + ivec2(1, 1))) + abs(DC(s + ivec2(-1, -1)) - DC(s + ivec2(-3, -3))) + abs(DC(s + ivec2(1, 1)) - DC(s + ivec2(-3, -3))));
    float wtne = 1.0 / (EPS + abs(DC(s + ivec2(1, -1)) - DC(s + ivec2(-1, 1))) + abs(DC(s + ivec2(1, -1)) - DC(s + ivec2(3, -3))) + abs(DC(s + ivec2(-1, 1)) - DC(s + ivec2(3, -3))));
    float wtsw = 1.0 / (EPS + abs(DC(s + ivec2(-1, 1)) - DC(s + ivec2(1, -1))) + abs(DC(s + ivec2(-1, 1)) - DC(s + ivec2(3, 3))) + abs(DC(s + ivec2(1, -1)) - DC(s + ivec2(-3, 3))));
    float wtse = 1.0 / (EPS + abs(DC(s + ivec2(1, 1)) - DC(s + ivec2(-1, -1))) + abs(DC(s + ivec2(1, 1)) - DC(s + ivec2(-3, 3))) + abs(DC(s + ivec2(-1, -1)) - DC(s + ivec2(3, 3))));
    float val = (wtnw * (1.325 * DC(s + ivec2(-1, -1)) - 0.175 * DC(s + ivec2(-3, -3)) - 0.075 * DC(s + ivec2(-3, -1)) - 0.075 * DC(s + ivec2(-1, -3)))
               + wtne * (1.325 * DC(s + ivec2(1, -1)) - 0.175 * DC(s + ivec2(3, -3)) - 0.075 * DC(s + ivec2(3, -1)) - 0.075 * DC(s + ivec2(1, 1)))
               + wtsw * (1.325 * DC(s + ivec2(-1, 1)) - 0.175 * DC(s + ivec2(-3, 3)) - 0.075 * DC(s + ivec2(-3, 1)) - 0.075 * DC(s + ivec2(-1, -1)))
               + wtse * (1.325 * DC(s + ivec2(1, 1)) - 0.175 * DC(s + ivec2(3, 3)) - 0.075 * DC(s + ivec2(3, 1)) - 0.075 * DC(s + ivec2(1, 3)))) / (wtnw + wtne + wtsw + wtse);
#undef DC
    if (cb) {
        o.r = val;   // at B sites c==0 -> D0 smoothed
    } else {
        o.g = val;   // at R sites c==1 -> D1 smoothed
    }
    emit(p, o);
}
