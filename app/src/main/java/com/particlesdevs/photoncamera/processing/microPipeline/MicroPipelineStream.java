package com.particlesdevs.photoncamera.processing.microPipeline;

import android.content.SharedPreferences;

import java.nio.ByteBuffer;
import java.util.function.Consumer;

/** Single camera producer, one persistent CPU consumer. Only the sampled grid crosses threads. */
public final class MicroPipelineStream implements AutoCloseable {
    private static final long MAX_INTERVAL_NS = 500_000_000L;

    /** Apply the optional creative look in place to the global RGB cube on this worker. */
    public interface PostLut {
        boolean apply(ByteBuffer cube);
    }

    public interface Correction {
        void run(PostLut look);
    }

    public interface Sink {
        // Borrow counts for this call; swap a non-null image for a writable RGBA buffer.
        ByteBuffer publish(long timestamp, int[] counts, ByteBuffer pixels, int rotation, boolean mirror);
    }

    public static final class Slot {
        public final ByteBuffer linear = ByteBuffer.allocateDirect(MicroPipeline.RGBA_BYTES * Short.BYTES);
        public final int[] counts = new int[3 * 256];
        private final float[] matrix = new float[9], gains = new float[3];
        private float saturation, contrast, shadows, variance;
        private boolean hasColor;
        private long timestamp, intervalNs;

        private Slot() {}

        // PreviewColor and Camera2 reuse their own arrays on the next image.
        public void setColor(float[] matrix, float[] gains, float saturation, float contrast,
                             float shadows, float variance) {
            System.arraycopy(matrix, 0, this.matrix, 0, 9);
            System.arraycopy(gains, 0, this.gains, 0, 3);
            this.saturation = saturation;
            this.contrast = contrast;
            this.shadows = shadows;
            this.variance = variance;
            hasColor = true;
        }
    }

    private final Slot first = new Slot(), second = new Slot();
    private final Sink sink;
    private final int rotation;
    private final boolean mirror;
    private final Consumer<Throwable> report;
    private ByteBuffer rgba = ByteBuffer.allocateDirect(MicroPipeline.RGBA_BYTES);
    // Guarded by this. No camera memory, preferences or native code under the lock.
    public final PreviewStats stats = new PreviewStats();
    private int superseded;
    private long lastSubmitted;
    private boolean hasSubmitted;
    private Slot active, pending, writing;
    private Runnable reload;
    private Correction correction;
    // Delivery may post to the UI. Keep its lifetime fence off the camera's
    // acquire/submit lock so a busy HUD cannot stall the ZSL producer.
    private final Object delivery = new Object();
    private volatile boolean closed;

    public MicroPipelineStream(SharedPreferences prefs, Sink sink, int rotation, boolean mirror,
                               Consumer<Throwable> report) {
        this(prefs, sink, rotation, mirror, report, new MicroPipeline.Jni());
    }

    MicroPipelineStream(SharedPreferences prefs, Sink sink, int rotation, boolean mirror,
                        Consumer<Throwable> report, MicroPipeline.Backend backend) {
        this.sink = sink;
        this.rotation = rotation;
        this.mirror = mirror;
        this.report = report;
        new Thread(() -> run(prefs, backend), "microPipeline").start();
    }

    /** Producer owns the slot until submit. A superseded pending frame is never queued. */
    public synchronized Slot acquire() {
        if (closed) return null;
        if (writing != null) throw new IllegalStateException("Previous grid still held by producer");
        if (pending != null) superseded++;
        pending = null;
        writing = active == first ? second : first;
        writing.hasColor = false;
        return writing;
    }

    public synchronized void submit(Slot slot, long timestamp) {
        if (closed) return;
        if (slot == null || slot != writing) throw new IllegalArgumentException("Not the acquired grid");
        writing = null;
        // LLF needs camera cadence, not the longer gap between successful renders.
        // Advance even for frames that will be superseded or have no color metadata.
        long dt = timestamp - lastSubmitted;
        slot.intervalNs = hasSubmitted && dt > 0 && dt <= MAX_INTERVAL_NS ? dt : 0;
        lastSubmitted = timestamp;
        hasSubmitted = true;
        slot.timestamp = timestamp;
        pending = slot;
        notify();
    }

    /** Same worker and lifecycle as RAW. Never create a FIFO of old LUTs. */
    public synchronized void scheduleCorrection(Correction task) {
        if (closed || correction == task) return;
        correction = task;
        notify();
    }

    private synchronized void scheduleReload(Runnable task) {
        if (closed) return;
        reload = task;
        notify();
    }

    private void run(SharedPreferences prefs, MicroPipeline.Backend backend) {
        MicroPipeline pipeline = null;
        try {
            // Never call this on CameraBackground, even if placement isn't supported.
            try {
                backend.preferEfficiencyCores();
            } catch (RuntimeException | LinkageError ignored) {
                // Optional hint; Android still schedules this worker normally.
            }
            try {
                pipeline = new MicroPipeline(prefs, this::scheduleReload, backend);
            } catch (RuntimeException | LinkageError e) {
                report.accept(e); // Keep publishing linear counts when development fails.
            }
            PostLut look = pipeline == null ? null : pipeline::applyPostLut;
            while (true) {
                Slot slot;
                int skipped;
                Runnable update;
                Correction fit;
                synchronized (this) {
                    while (!closed && pending == null && reload == null && correction == null) wait();
                    if (closed) return;
                    fit = correction;
                    correction = null;
                    update = reload;
                    reload = null;
                    slot = active = pending;
                    skipped = superseded;
                    if (slot != null) superseded = 0;
                    pending = null;
                }
                if (update != null) {
                    try {
                        update.run();
                    } catch (RuntimeException | LinkageError e) {
                        report.accept(e);
                    }
                }
                if (fit != null) {
                    try {
                        fit.run(look);
                    } catch (RuntimeException e) {
                        report.accept(e);
                    }
                }
                if (slot == null) continue;
                long start = System.nanoTime();
                stats.begin(start, skipped);
                boolean rendered = false;
                if (pipeline != null && slot.hasColor) {
                    try {
                        rendered = pipeline.render(slot.linear, slot.matrix, slot.gains, slot.saturation,
                                slot.contrast, slot.shadows, slot.variance, slot.intervalNs, rgba);
                        if (rendered) stats.developed(System.nanoTime() - start);
                    } catch (RuntimeException | LinkageError e) {
                        report.accept(e);
                        pipeline.close();
                        pipeline = null;
                        look = null;
                    }
                }
                synchronized (delivery) {
                    if (closed) return;
                    ByteBuffer spare = sink.publish(slot.timestamp, slot.counts, rendered ? rgba : null,
                            rotation, mirror);
                    if (rendered) rgba = spare;
                }
                synchronized (this) { active = null; }
                long now = System.nanoTime();
                if (!closed && stats.due(now)) {
                    int workers = rendered ? pipeline.lastWorkerCount() : 0;
                    android.util.Log.i("MicroPipeline", stats.summary(now, workers));
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | LinkageError e) {
            report.accept(e);
        } finally {
            close();
            if (pipeline != null) {
                try {
                    pipeline.close();
                } catch (RuntimeException | LinkageError e) {
                    report.accept(e);
                }
            }
        }
    }

    /** Invalidate pending work immediately. Only the worker destroys the native handle,
     * after an in-flight render returns. No callback can start after close returns. */
    @Override public void close() {
        synchronized (delivery) { closed = true; }
        synchronized (this) {
            writing = pending = null;
            correction = null;
            reload = null;
            notify();
        }
    }
}
