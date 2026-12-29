package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** A single global mapping. Corresponding measurements are an unordered set
 * of RGB pairs: no image coordinates or spatial weights enter the fit. */
final class PreviewCube {
    static final int EDGE = 17, COLORS = EDGE * EDGE * EDGE, BYTES = 4 * COLORS;
    static final int HIST = 3 * 256, STATS = HIST + 1200;
    private static final int SLICE = EDGE * EDGE;
    private final int[] axis = new int[EDGE], lower = new int[256];
    private final float[] fraction = new float[256];
    private final int[] sums = new int[4 * COLORS];
    private final int[] prior = new int[HIST];
    private final ByteBuffer curves = ByteBuffer.allocateDirect(4 * 256);
    private final PreviewLut tone = new PreviewLut();

    PreviewCube() {
        // Match cubePosition() in the shader. Two short intervals retain the
        // shadow knee at code 4 without another texture or an inverse pass.
        for (int i = 0; i < EDGE; i++) axis[i] = i < 2 ? 4 * i : 16 + ((i - 2) * 239 + 7) / 14;
        for (int x = 0; x < 256; x++) {
            float u = x <= 4 ? x / 4f : x <= 16 ? 1 + (x - 4) / 12f : 2 + (x - 16) * (14f / 239);
            lower[x] = Math.min(EDGE - 2, (int) u);
            fraction[x] = u - lower[x];
        }
    }

    boolean fit(long stamp, int[] dsp, int[] raw, ByteBuffer cube) {
        if (dsp.length != STATS || raw.length != STATS || !tone.update(stamp, dsp, raw, curves)) return false;
        // Histogram matching provides a fallback for colors missing from the
        // frame. It is worker scratch only, never uploaded to the viewfinder.
        for (int i = 0; i < 256; i++) for (int c = 0; c < 3; c++)
            prior[256 * c + i] = curves.get(4 * i + c) & 255;
        Arrays.fill(sums, 0);
        for (int j = HIST; j < STATS; j++) observe(dsp[j], raw[j]);
        int node = 0;
        for (int b : axis) for (int g : axis) for (int r : axis) {
            int i = 4 * node;
            // Shrink sparse evidence toward the global prior. Keep endpoints
            // anchored; estimate all other colors from their own RGB support.
            float scale = node == 0 || node == COLORS - 1 ? 0 : 1f / (sums[i + 3] + 3 * 256);
            int red = channel(node, 0, prior[r], scale);
            int green = channel(node, 1, prior[256 + g], scale);
            int blue = channel(node, 2, prior[512 + b], scale);
            cube.putInt(i, red << 24 | green << 16 | blue << 8 | 255);
            node++;
        }
        return true;
    }

    private int channel(int node, int c, int base, float scale) {
        float residual = sums[4 * node + c] * scale;
        return Math.max(0, Math.min(255, base + Math.round(residual)));
    }

    private void observe(int source, int target) {
        int r = source & 255, g = (source >> 8) & 255, b = (source >> 16) & 255;
        int dr = bounded((target & 255) - prior[r]);
        int dg = bounded(((target >> 8) & 255) - prior[256 + g]);
        int db = bounded(((target >> 16) & 255) - prior[512 + b]);
        int node = lower[r] + EDGE * lower[g] + SLICE * lower[b];
        float fr = fraction[r], fg = fraction[g], fb = fraction[b];
        // Trilinear splat in color space. Integer sums make any permutation
        // of the same observations produce exactly the same cube.
        for (int z = 0; z < 2; z++) for (int y = 0; y < 2; y++) {
            float w = 256 * (z == 0 ? 1 - fb : fb) * (y == 0 ? 1 - fg : fg);
            int i = 4 * (node + z * SLICE + y * EDGE);
            add(i, Math.round(w * (1 - fr)), dr, dg, db);
            add(i + 4, Math.round(w * fr), dr, dg, db);
        }
    }

    private static int bounded(int delta) { return Math.max(-32, Math.min(32, delta)); }

    private void add(int i, int w, int r, int g, int b) {
        sums[i] += w * r;
        sums[i + 1] += w * g;
        sums[i + 2] += w * b;
        sums[i + 3] += w;
    }
}
