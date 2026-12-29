package com.particlesdevs.photoncamera.capture;

import android.media.Image;
import android.media.ImageReader;
import android.view.Surface;

import androidx.annotation.Nullable;

/**
 * One camera output generation. ImageReader.close() invalidates even acquired Images,
 * including direct buffers in use by native workers. Stop admission at detach, but
 * release the reader only after both the camera and every frame owner are done.
 */
public final class CameraImageReader implements AutoCloseable {
    private final ImageReader reader;
    private int outstanding;
    private boolean retired;
    private boolean closeRequested;

    public CameraImageReader(ImageReader reader) {
        this.reader = reader;
    }

    ImageReader reader() { return reader; }
    Surface getSurface() { return reader.getSurface(); }
    public int getImageFormat() { return reader.getImageFormat(); }

    @Nullable public synchronized Frame acquire() {
        if (retired) return null;
        Image image;
        try {
            image = reader.acquireNextImage();
        } catch (IllegalStateException unavailable) {
            // The previous burst can still hold maxImages. Retry on the next notification.
            return null;
        }
        if (image == null) return null;
        outstanding++;
        return new Frame(this, image);
    }

    synchronized boolean isRetired() { return retired; }

    // Gallery teardown may close the device on a different thread, after detachment.
    synchronized void retire() { retired = true; }

    @Override public void close() {
        synchronized (this) {
            if (closeRequested) return;
            retired = closeRequested = true;
            if (outstanding != 0) return;
        }
        reader.close();
    }

    private void release() {
        synchronized (this) {
            if (--outstanding != 0 || !closeRequested) return;
        }
        reader.close();
    }

    /** Transfer this handle, not the borrowed Image, when handing work to another thread. */
    public static final class Frame implements AutoCloseable {
        private final CameraImageReader owner;
        private final Image image;
        private boolean closed;

        private Frame(CameraImageReader owner, Image image) {
            this.owner = owner;
            this.image = image;
        }

        public Image image() { return image; }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            try {
                image.close();
            } finally {
                owner.release();
            }
        }
    }
}
