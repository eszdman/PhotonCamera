package com.particlesdevs.photoncamera.capture;

import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;

import androidx.annotation.NonNull;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.util.Log;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Collects either the rolling preview window or an on-press burst at the sensor's FPS cap. */
final class ZslCapture {
    private static final String TAG = "ZslCapture";

    interface Listener {
        void onCaptured(List<Image> images, CaptureResult result, CaptureRequest request, boolean fromPreview);
    }

    private final Listener listener;
    private final Runnable onAbort;
    private final Runnable onRefill;
    private final ArrayDeque<Image> images = new ArrayDeque<>();
    private volatile boolean awaitingRefill;
    private volatile OnDemandBurst active;

    ZslCapture(Listener listener, Runnable onAbort, Runnable onRefill) {
        this.listener = listener;
        this.onAbort = onAbort;
        this.onRefill = onRefill;
    }

    boolean awaitingRefill() {
        return awaitingRefill;
    }

    void clear() {
        synchronized (images) {
            while (!images.isEmpty()) images.removeFirst().close();
        }
    }

    private List<Image> drain(boolean fromPreview) {
        synchronized (images) {
            List<Image> frames = new ArrayList<>(images);
            images.clear();
            if (fromPreview) awaitingRefill = true;
            return frames;
        }
    }

    void capturePreview(CaptureResult result, CaptureRequest request) {
        listener.onCaptured(drain(true), result, request, true);
    }

    void onImageAvailable(ImageReader reader, boolean onDemand) {
        Image image;
        try {
            image = reader.acquireNextImage();
        } catch (IllegalStateException unavailable) {
            // A large burst can still be copying when the preview refills. Retry next callback.
            return;
        }
        if (image == null) return;
        if (onDemand) {
            OnDemandBurst burst = active;
            if (burst == null) {
                image.close();
                return;
            }
            synchronized (images) {
                images.addLast(image);
            }
            burst.maybeFinish();
            return;
        }
        // Keep refilling during encoding so the next tap doesn't wait for a whole window.
        synchronized (images) {
            images.addLast(image);
            if (awaitingRefill) {
                awaitingRefill = false;
                onRefill.run();
            }
            int maxFrames = Math.min(PhotonCamera.getSettings().getActiveFrameCount(), 37);
            while (images.size() > maxFrames) images.removeFirst().close();
        }
    }

    void captureOnDemand(CameraCaptureSession session, List<CaptureRequest> requests, Handler handler) {
        OnDemandBurst burst = new OnDemandBurst(requests.size(), handler);
        active = burst;
        try {
            session.captureBurst(requests, burst, handler);
        } catch (Exception e) {
            Log.e(TAG, "on-demand ZSL burst failed", e);
            active = null;
            onAbort.run();
            return;
        }
        // Watchdog for devices that never send a sequence callback.
        if (handler != null) handler.postDelayed(burst::finish, 2000L + requests.size() * 200L);
    }

    void finishOnClose(Handler handler) {
        OnDemandBurst burst = active;
        if (handler != null && burst != null) handler.post(burst::finish);
    }

    // Identity guards late results and timers from an earlier burst. Camera callbacks and
    // finish run on the background handler; either images or results can arrive first.
    private final class OnDemandBurst extends CameraCaptureSession.CaptureCallback {
        private final int target;
        private final Handler handler;
        private int results;
        private CaptureResult lastResult;
        private CaptureRequest lastRequest;

        OnDemandBurst(int target, Handler handler) {
            this.target = target;
            this.handler = handler;
        }

        @Override public void onCaptureCompleted(@NonNull CameraCaptureSession session,
                @NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
            if (active != this) return;
            PhotonCamera.getGyro().recordCaptureResult(result, CaptureController.mCameraCharacteristics);
            lastResult = result;
            lastRequest = request;
            results++;
            maybeFinish();
        }

        @Override public void onCaptureSequenceCompleted(@NonNull CameraCaptureSession session,
                int sequenceId, long frameNumber) {
            if (handler != null) handler.postDelayed(this::finish, 200);
        }

        void maybeFinish() {
            if (results < target) return;
            synchronized (images) {
                if (images.size() < target) return;
            }
            finish();
        }

        void finish() {
            if (active != this) return;
            active = null;
            if (results == 0) {
                Log.w(TAG, "on-demand ZSL: no capture results, aborting");
                onAbort.run();
                return;
            }
            List<Image> frames = drain(false);
            Log.d(TAG, "on-demand ZSL burst finished: " + frames.size() + "/" + target
                    + " frames, " + results + " results");
            listener.onCaptured(frames, lastResult, lastRequest, false);
        }
    }
}
