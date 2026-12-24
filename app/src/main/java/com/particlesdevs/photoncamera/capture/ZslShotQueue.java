package com.particlesdevs.photoncamera.capture;

import java.util.ArrayDeque;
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
