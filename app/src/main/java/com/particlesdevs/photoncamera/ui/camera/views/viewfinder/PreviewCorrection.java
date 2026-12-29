package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import com.particlesdevs.photoncamera.capture.CaptureController;
import com.particlesdevs.photoncamera.processing.microPipeline.MicroPipelineStream;

import java.nio.ByteBuffer;

/** One live viewfinder binding. RAW availability, not HUD visibility, drives correction. */
public final class PreviewCorrection implements CaptureController.RawHistogramListener {
    private final int[] developed = new int[PreviewCube.STATS];
    private volatile PreviewLutMailbox mailbox;
    private volatile long lastRawArrival;
    private volatile int generation;

    @Override public void onRawWorker(MicroPipelineStream stream) {
        mailbox = new PreviewLutMailbox(stream::scheduleCorrection, stream.stats);
    }

    @Override public void onRawReset() {
        // The old worker has stopped delivering before the reader is replaced.
        lastRawArrival = 0;
        mailbox = null;
        generation++;
    }

    @Override public ByteBuffer onRawHistogram(long timestamp, int[] linear, ByteBuffer pixels,
                                               int rotation, boolean mirror) {
        // Only post-LLF pixels train the LUT. The RAW histogram is independent.
        if (timestamp > 0 && pixels != null && DspHistogram.count(pixels, developed)) {
            PreviewLutMailbox active = mailbox;
            if (active != null) active.developed(timestamp, developed);
            lastRawArrival = System.nanoTime();
        }
        return pixels;
    }

    void drawn(long frame, long applied) {
        PreviewLutMailbox active = mailbox;
        if (active != null) active.stats.drawn(frame, applied);
    }

    int generation() { return generation; }

    boolean needsAnalysis() {
        long arrival = lastRawArrival;
        return arrival != 0 && System.nanoTime() - arrival < 500_000_000L;
    }

    void onHistogram(long timestamp, int[] counts) {
        PreviewLutMailbox active = mailbox;
        if (active != null && timestamp > 0) active.system(timestamp, counts);
    }

    long latest() {
        PreviewLutMailbox active = mailbox;
        return active == null ? 0 : active.latest();
    }

    long copyNewer(long previous, long now, ByteBuffer table) {
        PreviewLutMailbox active = mailbox;
        return active == null ? 0 : active.copyNewer(previous, now, table);
    }
}
