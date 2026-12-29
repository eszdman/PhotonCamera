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
import com.particlesdevs.photoncamera.capture.CameraImageReader.Frame;
import com.particlesdevs.photoncamera.util.Log;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** Collects either the rolling preview window or an on-press burst at the sensor's FPS cap. */
final class ZslCapture {
    private static final String TAG = "ZslCapture";

    interface Listener {
        void onCaptured(List<Frame> images, CaptureResult result, CaptureRequest request, boolean fromPreview);
    }

    /** Borrow only until return: ZSL retains exclusive ownership of the image. */
    interface PreviewTap {
        void onPreviewImage(ImageReader reader, Image image);
    }

    private final PreviewTap tap;
    private final Listener listener;
    private final Runnable onAbort;
    private final Runnable onRefill;
    private final ArrayDeque<Frame> images = new ArrayDeque<>();
    private volatile boolean awaitingRefill;
    private OnDemandBurst active;
    private long generation;

    ZslCapture(Listener listener, Runnable onAbort, Runnable onRefill, PreviewTap tap) {
        this.tap = tap;
        this.listener = listener;
        this.onAbort = onAbort;
        this.onRefill = onRefill;
    }

    boolean awaitingRefill() {
        return awaitingRefill;
    }

    synchronized void clear() {
        generation++;
        awaitingRefill = false;
        while (!images.isEmpty()) images.removeFirst().close();
    }

    private List<Frame> drain() {
        List<Frame> frames = new ArrayList<>(images);
        images.clear();
        return frames;
    }

    synchronized void capturePreview(CaptureResult result, CaptureRequest request) {
        awaitingRefill = true;
        listener.onCaptured(drain(), result, request, true);
    }

    void onImageAvailable(CameraImageReader source, boolean onDemand) {
        long token;
        synchronized (this) {
            token = generation;
        }
        Frame frame = source.acquire();
        if (frame == null) return;
        boolean transferred = false;
        try {
            // Don't hold the ring lock during preview analysis. Retirement may run here.
            if (!onDemand) tap.onPreviewImage(source.reader(), frame.image());
            synchronized (this) {
                if (token != generation || source.isRetired() || (onDemand && active == null)) return;
                images.addLast(frame);
                transferred = true;
                if (onDemand) {
                    active.maybeFinish();
                    return;
                }
                if (awaitingRefill) {
                    awaitingRefill = false;
                    onRefill.run();
                }
                int maxFrames = Math.min(PhotonCamera.getSettings().getActiveFrameCount(), 37);
                while (images.size() > maxFrames) images.removeFirst().close();
            }
        } finally {
            if (!transferred) frame.close();
        }
    }

    void captureOnDemand(CameraImageReader source, CameraCaptureSession session,
                         List<CaptureRequest> requests, Handler handler) {
        OnDemandBurst burst = new OnDemandBurst(requests.size(), handler);
        synchronized (this) {
            if (source == null || source.isRetired()) {
                onAbort.run();
                return;
            }
            active = burst;
        }
        try {
            session.captureBurst(requests, burst, handler);
        } catch (Exception e) {
            Log.e(TAG, "on-demand ZSL burst failed", e);
            synchronized (this) {
                if (active != burst) return;
                active = null;
                clear();
                onAbort.run();
            }
            return;
        }
        // Watchdog for devices that never send a sequence callback.
        if (handler != null) handler.postDelayed(burst::finish, 2000L + requests.size() * 200L);
    }

    // Atomically hand off any partial capture before the handler stops or a new ring opens.
    synchronized void finishOnClose() {
        if (active != null) active.finish();
        clear();
    }

    // Identity guards late results and timers from an earlier burst. Camera callbacks and
    // teardown can race; both publish results and drain frames under the ring lock.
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
            synchronized (ZslCapture.this) {
                if (active != this) return;
                PhotonCamera.getGyro().recordCaptureResult(result, CaptureController.mCameraCharacteristics);
                lastResult = result;
                lastRequest = request;
                results++;
                maybeFinish();
            }
        }

        @Override public void onCaptureSequenceCompleted(@NonNull CameraCaptureSession session,
                int sequenceId, long frameNumber) {
            if (handler != null) handler.postDelayed(this::finish, 200);
        }

        void maybeFinish() {
            if (results >= target && images.size() >= target) finish();
        }

        void finish() {
            synchronized (ZslCapture.this) {
                if (active != this) return;
                active = null;
                if (results == 0) {
                    Log.w(TAG, "on-demand ZSL: no capture results, aborting");
                    clear();
                    onAbort.run();
                    return;
                }
                List<Frame> frames = drain();
                Log.d(TAG, "on-demand ZSL burst finished: " + frames.size() + "/" + target
                        + " frames, " + results + " results");
                listener.onCaptured(frames, lastResult, lastRequest, false);
            }
        }
    }
}
