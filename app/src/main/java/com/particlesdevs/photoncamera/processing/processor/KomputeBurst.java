//
// Created by eszdman on 19.11.2026.
//

package com.particlesdevs.photoncamera.processing.processor;

import android.content.res.AssetManager;
import android.graphics.Point;
import android.util.Pair;
import androidx.annotation.Keep;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.GyroAlignment;
import com.particlesdevs.photoncamera.processing.ImageFrame;
import com.particlesdevs.photoncamera.processing.postpipeline.PostPipeline;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.DynamicNoiseStore;
import com.particlesdevs.photoncamera.settings.TunableSettingsAdapter;
import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.util.Log;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

// One synchronous capture. JNI borrows the direct buffers only for the duration of each call.
@Keep
final class KomputeBurst {
    private final ArrayList<ImageFrame> frames;
    private final Parameters params;
    ByteBuffer bayer;
    private ByteBuffer kernels;
    private static final ExecutorService COLLECT_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "FrameCollect");
        t.setDaemon(true);
        return t;
    });
    private Point kernelSize;
    private float kernelSigma;

    private KomputeBurst(ArrayList<ImageFrame> frames, Parameters params) {
        this.frames = frames;
        this.params = params;
    }

    static KomputeBurst merge(ArrayList<ImageFrame> frames, Parameters params) {
        return merge(frames, params, null);
    }

    static KomputeBurst merge(ArrayList<ImageFrame> frames, Parameters params, Object replayDiagnostics) {
        KomputeBurst shot = new KomputeBurst(frames, params);
        try {
            shot.run(replayDiagnostics);
            return shot;
        } catch (LinkageError e) {
            throw new IllegalStateException("Native ESD4D is unavailable", e);
        } finally {
            for (ImageFrame frame : frames) if (frame.buffer != null) frame.close();
        }
    }

    private void run(Object replayDiagnostics) {
        long prepareStart = android.os.SystemClock.elapsedRealtimeNanos();
        int pixels = Math.multiplyExact(params.rawSize.x, params.rawSize.y);
        for (ImageFrame f : frames) {
            if (f.width != params.rawSize.x || f.height != params.rawSize.y || f.buffer == null ||
                    !f.buffer.isDirect() || f.packedBits < 0 || f.packedBits > 16 ||
                    (f.packedBits == 0 && f.buffer.capacity() != 2L * pixels) ||
                    (f.packedBits != 0 && (f.fp16 || f.buffer.capacity() < (pixels * (long)f.packedBits + 7) / 8)))
                throw new IllegalArgumentException("Invalid RAW buffer for frame " + f.number);
        }
        System.loadLibrary("ncnnMl");
        double[] tuning = TunableSettingsAdapter.mergePacket(PhotonCamera.getSettingsManagerStatic().getDefaultPreferences().getAll());
        double s = 0, o = 0;
        for (Pair<Double,Double> n : params.noiseModeler.baseModel) { s += n.first; o += n.second; }
        boolean success = false;
        try {
            long prepareNs = android.os.SystemClock.elapsedRealtimeNanos() - prepareStart;
            String nativeStages = mergeWithTunables(params.rawSize.x, params.rawSize.y, params.cfaPattern, params.whiteLevel, params.blackLevel,
                    s/3, o/3, params.binned,
                    (float)PhotonCamera.getSettings().mergeStrength, tuning,
                    PhotonCamera.getAppContext().getCacheDir().getAbsolutePath(), PhotonCamera.getAppContext().getAssets(), replayDiagnostics);
            params.mergeStages = String.format(java.util.Locale.US, " javaSetup=%.1f", prepareNs / 1e6) + nativeStages;
            Log.d("CaptureTiming", "Vulkan merge wall ms (" + frames.size() + " frames)" + params.mergeStages);
            success = true;
        } finally {
            if (!success) {
                if (bayer != null) Allocator.free(bayer);
                releaseKernels();
            }
        }
    }

    private native String mergeWithTunables(int w, int h, int cfa, int white, float[] black, double s, double o,
            boolean binned, float strength, double[] tunables, String cache, AssetManager assets, Object replayDiagnostics);
    private static native void add(long burst, int index, ByteBuffer raw, int bits, boolean fp16, float exposure,
            int iso, int x, int y, boolean binned, float[] homography);

    private void addFrame(long burst, int index, ImageFrame ref, ImageFrame frame, boolean useGyro) {
        float[] h = useGyro && frame != ref ? GyroAlignment.between(ref, frame, params) : null;
        add(burst, index, frame.buffer, frame.packedBits, frame.fp16, frame.pair.layerMpy,
                frame.pair.iso, frame.cropOriginX, frame.cropOriginY, frame.binned,
                h == null ? null : GyroAlignment.columnMajor(h));
    }

    private void collect(long burst, boolean useGyro) {
        ImageFrame ref = frames.get(0);
        int count = frames.size();
        // Packed10 frames are borrowed by native code as spans (zero-copy);
        // their buffers must stay alive until the burst finishes, so collect
        // never closes frames -- merge()'s finally block does.
        if (count <= 2) {
            for (int i = 0; i < count; i++) {
                ImageFrame frame = frames.get(i);
                addFrame(burst, i, ref, frame, useGyro);
            }
            return;
        }
        // Register frames concurrently into indexed slots so frame order
        // (and the reference at index 0) is preserved.
        List<Future<?>> tasks = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final int index = i;
            final ImageFrame frame = frames.get(i);
            tasks.add(COLLECT_POOL.submit(() -> {
                addFrame(burst, index, ref, frame, useGyro);
                return null;
            }));
        }
        Throwable failure = null;
        boolean interrupted = false;
        for (Future<?> task : tasks) {
            try {
                task.get();
            } catch (InterruptedException e) {
                interrupted = true;
                Thread.interrupted();
                if (failure == null) failure = e;
            } catch (ExecutionException e) {
                if (failure == null) failure = e.getCause();
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (failure != null) {
            if (failure instanceof RuntimeException) throw (RuntimeException) failure;
            throw new IllegalStateException("Frame collect failed", failure);
        }
    }

    private double[] calibration(boolean commit, double s, double o, float confidence) {
        DynamicNoiseStore store = DynamicNoiseStore.dynamicNoiseStore;
        ImageFrame reference = frames.get(0);
        DynamicNoiseStore.NoiseEstimate n = commit
                ? store.commitAndGet(params.physicalID, reference.pair.iso,
                        s, o, reference.pair.exposure / 1e9, params.binned, confidence)
                : store.getEstimate(params.physicalID, reference.pair.iso, params.binned);
        return n == null ? null : new double[]{n.s, n.o};
    }

    private ByteBuffer allocateBayer(int bytes) {
        bayer = Allocator.allocate(bytes);
        return bayer;
    }

    private ByteBuffer allocateKernels(int w, int h, float sigma) {
        kernelSigma = sigma;
        kernelSize = new Point(w,h);
        kernels = Allocator.allocate(Math.multiplyExact(Math.multiplyExact(w,h), 8));
        return kernels;
    }

    private void appliedNoise(double s, double o) {
        java.util.Arrays.fill(params.noiseModeler.baseModel, new Pair<>(s,o));
        params.noiseModeler.setAdaptiveMpy(1);
    }

    void handOffKernels(PostPipeline pipeline) {
        pipeline.kernelParams = kernels.order(ByteOrder.nativeOrder()).asShortBuffer();
        pipeline.kernelParamsSize = kernelSize;
        pipeline.kernelSigma = kernelSigma;
        pipeline.kernelParamsBase = kernels;
        kernels = null;
    }

    void releaseKernels() {
        if (kernels != null) Allocator.free(kernels);
        kernels = null;
    }
}
