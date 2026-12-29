package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import java.util.Arrays;

/** Two producers (preview worker and GL); the worker takes only the newest complete pair.
 * No exposure of the producer's buffers, and no LUT fitting under this lock. */
final class PreviewLutPairs {
    private static final int HISTORY = 6, BINS = PreviewCube.STATS;
    private final History raw = new History(), system = new History();
    private long delivered;

    synchronized void reset() {
        Arrays.fill(raw.times, 0);
        Arrays.fill(system.times, 0);
        delivered = 0;
    }

    synchronized void developed(long timestamp, int[] counts) {
        if (timestamp > delivered) raw.put(timestamp, counts);
    }

    synchronized void dsp(long timestamp, int[] counts) {
        if (timestamp > delivered) system.put(timestamp, counts);
    }

    synchronized long take(long now, int[] dspOut, int[] developedOut) {
        long best = delivered;
        int r = -1, s = -1;
        for (int i = 0; i < HISTORY; ++i) {
            long t = raw.times[i];
            if (t <= best || t > now) continue;
            for (int j = 0; j < HISTORY; ++j) {
                if (system.times[j] == t) {
                    r = i;
                    s = j;
                    best = t;
                    break;
                }
            }
        }
        if (r < 0) return 0;
        System.arraycopy(system.bins[s], 0, dspOut, 0, BINS);
        System.arraycopy(raw.bins[r], 0, developedOut, 0, BINS);
        return delivered = best;
    }

    private static final class History {
        final long[] times = new long[HISTORY];
        final int[][] bins = new int[HISTORY][BINS];
        int next;

        void put(long timestamp, int[] counts) {
            times[next] = timestamp;
            System.arraycopy(counts, 0, bins[next], 0, BINS);
            next = (next + 1) % HISTORY;
        }
    }
}
