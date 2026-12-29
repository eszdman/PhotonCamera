package com.particlesdevs.photoncamera.ui.camera;

import com.particlesdevs.photoncamera.ui.camera.views.viewfinder.PreviewScopeAnalyzer;

import java.util.function.Consumer;
import java.util.function.Predicate;

/** Latest linear RAW counts only. No image ownership or dependency on a GL readback. */
final class RawHistogramDisplay implements Consumer<int[]>, Runnable {
    private static final int BINS = PreviewScopeAnalyzer.HISTOGRAM_BINS;
    private final Predicate<Runnable> post;
    private final Consumer<int[][]> display;
    private final int[] pending = new int[3 * BINS];
    private final int[][] ui = new int[3][BINS];
    private boolean posted;

    RawHistogramDisplay(Predicate<Runnable> post, Consumer<int[][]> display) {
        this.post = post;
        this.display = display;
    }

    @Override public synchronized void accept(int[] counts) {
        // The camera can reuse its array as soon as this call returns.
        System.arraycopy(counts, 0, pending, 0, pending.length);
        if (!posted) posted = post.test(this);
    }

    @Override public void run() {
        synchronized (this) {
            posted = false;
            for (int c = 0; c < 3; ++c) System.arraycopy(pending, c * BINS, ui[c], 0, BINS);
        }
        display.accept(ui);
    }
}
