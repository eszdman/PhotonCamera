package com.particlesdevs.photoncamera.processing.microPipeline;

import android.content.SharedPreferences;

import androidx.annotation.Keep;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.settings.TunablePreferences;
import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunablePngPreference;

import java.nio.ByteBuffer;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/** One CPU RAW development stream. Native owns active settings and per-frame metering scratch. */
public final class MicroPipeline implements AutoCloseable {
    private final SharedPreferences preferences;
    private final Backend backend;
    private long handle;
    public static final int RGBA_BYTES = 320 * 240 * 4;
    private final AtomicBoolean queued = new AtomicBoolean();
    // SharedPreferences only retains a weak reference. Queue at most one reload
    // on the stream worker, never a frame or a camera buffer.
    private final SharedPreferences.OnSharedPreferenceChangeListener listener;

    public MicroPipeline(SharedPreferences preferences, Executor worker) {
        this(preferences, worker, new Jni());
    }

    MicroPipeline(SharedPreferences preferences, Executor worker, Backend backend) {
        this.preferences = preferences;
        this.backend = backend;
        listener = (source, key) -> {
            if ((key == null || TunablePreferences.isTunable(key)) && queued.compareAndSet(false, true))
                worker.execute(this::reload);
        };
        handle = backend.create();
        if (handle == 0) throw new IllegalStateException("Could not create RAW preview pipeline");
        try {
            preferences.registerOnSharedPreferenceChangeListener(listener);
            reload();
        } catch (RuntimeException | Error e) {
            close();
            throw e;
        }
    }

    private synchronized void reload() {
        // Clear before reading so an edit during configuration is not lost. A
        // rejected snapshot leaves the previous native config live.
        queued.set(false);
        if (handle != 0) backend.configure(handle, TunablePreferences.snapshot(preferences.getAll()));
    }

    public boolean render(ByteBuffer linear, float[] matrix, float[] gains,
                          float saturation, float contrast, float shadows,
                          float variance, ByteBuffer rgba) {
        return render(linear, matrix, gains, saturation, contrast, shadows, variance, 0L, rgba);
    }

    synchronized boolean render(ByteBuffer linear, float[] matrix, float[] gains,
                                float saturation, float contrast, float shadows,
                                float variance, long intervalNs, ByteBuffer rgba) {
        if (handle == 0) return false;
        return backend.develop(handle, linear, matrix, gains, saturation, contrast, shadows,
                variance, intervalNs, rgba);
    }

    synchronized int lastWorkerCount() {
        return handle == 0 ? 0 : backend.lastWorkerCount(handle);
    }

    synchronized boolean applyPostLut(ByteBuffer cube) {
        return handle != 0 && cube.isDirect() && !cube.isReadOnly() && cube.limit() == 4 * 17 * 17 * 17
                && backend.applyPostLut(handle, cube);
    }

    @Override public synchronized void close() {
        if (handle == 0) return;
        long previous = handle;
        handle = 0;
        try {
            preferences.unregisterOnSharedPreferenceChangeListener(listener);
        } finally {
            backend.destroy(previous);
        }
    }

    interface Backend {
        int preferEfficiencyCores();
        default int lastWorkerCount(long handle) { return 1; }
        long create();
        boolean configure(long handle, String[] preferences);
        boolean applyPostLut(long handle, ByteBuffer cube);
        boolean develop(long handle, ByteBuffer linear, float[] matrix, float[] gains,
                        float saturation, float contrast, float shadows, float variance,
                        long intervalNs, ByteBuffer rgba);
        void destroy(long handle);
    }

    // Defer loading until the production backend is used, not when testing the stream lifecycle.
    static final class Jni implements Backend {
        static { System.loadLibrary("galleryHistogram"); }

        @Override public int preferEfficiencyCores() { return MicroPipeline.preferEfficiencyCores(); }
        @Override public int lastWorkerCount(long handle) { return MicroPipeline.workerCount(handle); }
        @Override public long create() { return MicroPipeline.create(); }
        @Override public boolean configure(long handle, String[] preferences) {
            return MicroPipeline.configure(handle, preferences,
                    TunablePngPreference.postLutPath(PhotonCamera.getAppContext(), preferences));
        }
        @Override public boolean develop(long handle, ByteBuffer linear, float[] matrix, float[] gains,
                                         float saturation, float contrast, float shadows, float variance,
                                         long intervalNs, ByteBuffer rgba) {
            return MicroPipeline.develop(handle, linear, matrix, gains, saturation, contrast, shadows,
                    variance, intervalNs, rgba);
        }
        @Override public boolean applyPostLut(long handle, ByteBuffer cube) {
            return MicroPipeline.applyPostLut(handle, cube);
        }
        @Override public void destroy(long handle) { MicroPipeline.destroy(handle); }
    }

    @Keep private static native int preferEfficiencyCores();
    @Keep private static native int workerCount(long handle);
    @Keep private static native long create();
    @Keep private static native boolean applyPostLut(long handle, ByteBuffer cube);
    @Keep private static native boolean configure(long handle, String[] preferences, byte[] lutPath);
    @Keep private static native boolean develop(long handle, ByteBuffer linear, float[] matrix, float[] gains,
            float saturation, float contrast, float shadows, float variance, long intervalNs, ByteBuffer rgba);
    @Keep private static native void destroy(long handle);
}
