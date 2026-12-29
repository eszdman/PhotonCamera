package com.particlesdevs.photoncamera.capture;

import com.particlesdevs.photoncamera.capture.CameraImageReader.Frame;
import com.particlesdevs.photoncamera.processing.RawBurst;
import com.particlesdevs.photoncamera.processing.ZslShot;
import com.particlesdevs.photoncamera.util.Log;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** One sensor/copy operation at a time, independent of the serial HDRX saver. */
final class ZslShotQueue {
    private static final int MAX_SHOTS = 3; // includes the shot being saved
    // Stop admitting more shots once retained RAW inputs reach this watermark.
    // A single large burst can exceed it; never drop a shot already captured.
    private static final long RAW_WATERMARK = 512L << 20;

    private static final class Shot {
        final long bytes;
        final Runnable save;

        Shot(long bytes, Runnable save) {
            this.bytes = bytes;
            this.save = save;
        }
    }

    private final ArrayDeque<Shot> shots = new ArrayDeque<>();
    private final Runnable onChanged;
    private final Consumer<RuntimeException> onError;
    private boolean capturing;
    private long retainedBytes;

    ZslShotQueue(Runnable onChanged, Consumer<RuntimeException> onError) {
        this.onChanged = onChanged;
        this.onError = onError;
    }

    synchronized boolean hasWork() {
        return capturing || !shots.isEmpty();
    }

    synchronized boolean isBlocked() {
        return capturing || shots.size() >= MAX_SHOTS || retainedBytes >= RAW_WATERMARK;
    }

    synchronized boolean tryBeginCapture() {
        if (isBlocked()) return false;
        capturing = true;
        return true;
    }

    void cancelCapture() {
        synchronized (this) {
            capturing = false;
        }
        onChanged.run();
    }

    /** Transfer a reserved capture to the copy worker, releasing camera images before encoding. */
    void submit(Executor executor, ZslShot shot, List<Frame> images, Consumer<RawBurst> prepare) {
        try {
            executor.execute(() -> {
                long bytes;
                try {
                    prepare.accept(shot.burst);
                    bytes = shot.burst.retainedBytes();
                } catch (RuntimeException e) {
                    shot.close();
                    onError.accept(e);
                    cancelCapture();
                    return;
                } finally {
                    // Also covers images skipped before submission or on camera teardown.
                    for (Frame frame : images) frame.close();
                }
                if (shot.burst.frames.isEmpty()) {
                    Log.w("ZslShotQueue", "ZSL: no usable frames");
                    cancelCapture();
                    return;
                }
                enqueue(bytes, shot);
            });
        } catch (RejectedExecutionException e) {
            for (Frame frame : images) frame.close();
            cancelCapture();
        }
    }

    /** Called by the copy worker. The first worker drains the FIFO; later workers
     * hand off their owned frames and return, never parking behind a long encode. */
    void enqueue(long bytes, Runnable save) {
        Shot shot = new Shot(bytes, save);
        boolean drain;
        synchronized (this) {
            if (!capturing) throw new IllegalStateException("No ZSL capture reserved");
            capturing = false;
            drain = shots.isEmpty();
            shots.addLast(shot);
            retainedBytes += bytes;
        }
        onChanged.run();
        if (!drain) return;
        while (shot != null) {
            try {
                shot.save.run();
            } catch (RuntimeException e) {
                onError.accept(e);
            } finally {
                synchronized (this) {
                    retainedBytes -= shots.removeFirst().bytes;
                    shot = shots.peekFirst();
                }
                onChanged.run();
            }
        }
    }
}
