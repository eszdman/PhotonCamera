package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

/** Presentation offset from the camera callback, not extra work per frame.
 * The live 25 fps trace put P95 RAW+readback availability at 13.4 ms after
 * preview arrival. Give it ~1.6 ms of slack, but keep most of each period free. */
final class PreviewPhase {
    private static final long MAX_NS = 15_000_000L;
    private long last;
    private int recovery;

    void reset() { last = 0; recovery = 0; }

    long delayMillis(long stamp, long latestFit, long elapsedNs) {
        long previous = last;
        last = stamp;
        long interval = stamp - previous;
        if (previous <= 0 || interval <= 0 || interval > 250_000_000L || elapsedNs < 0) {
            recovery = 0;
            return 0;
        }
        // The previous frame had one whole camera period to publish its LUT.
        // A miss (including a dropped RAW) immediately selects async display.
        if (latestFit < previous) {
            recovery = 4;
            return 0;
        }
        if (recovery > 0 && --recovery > 0) return 0;
        long remaining = Math.min(MAX_NS, interval * 2 / 5) - elapsedNs;
        return Math.max(0, (remaining + 500_000L) / 1_000_000L);
    }
}
