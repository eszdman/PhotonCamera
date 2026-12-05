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
import com.particlesdevs.photoncamera.processing.ml.ImageNoiseEstimator;
import com.particlesdevs.photoncamera.processing.opengl.postpipeline.PostPipeline;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.DynamicNoiseStore;
import com.particlesdevs.photoncamera.settings.TunableInjector;
import com.particlesdevs.photoncamera.settings.merge.ESD4D;
import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.util.Log;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;

// One synchronous capture. JNI borrows the direct buffers only for the duration of each call.
@Keep
final class KomputeBurst {
    private final ArrayList<ImageFrame> frames;
    private final Parameters params;
    private final ESD4D tuning = new ESD4D();
    private boolean useGyro;
    private boolean consumed;
    ByteBuffer bayer;
    private ByteBuffer kernels;
    private Point kernelSize;
    private float kernelSigma;

    private KomputeBurst(ArrayList<ImageFrame> frames, Parameters params) {
        this.frames = frames;
        this.params = params;
    }

    static KomputeBurst tryMerge(ArrayList<ImageFrame> frames, Parameters params) {
        KomputeBurst shot = new KomputeBurst(frames, params);
        try {
            if (!shot.run()) return null;
            return shot;
        } catch (RuntimeException | LinkageError e) {
            if (shot.consumed) throw new IllegalStateException("Kompute burst failed after input transfer", e);
            Log.w("HdrxProcessor", "Using GLES for this burst: " + e);
            return null;
        } finally {
            if (shot.consumed) for (ImageFrame frame : frames) if (frame.buffer != null) frame.close();
        }
    }

    private boolean run() {
        long prepareStart = android.os.SystemClock.elapsedRealtimeNanos();
        TunableInjector.inject(tuning);
        if (!tuning.supportsKomputeMerge()) return false;
        useGyro = tuning.gyroOnly || (tuning.gyroPrealignment && "halide".equals(tuning.alignerSelect));
        int pixels = Math.multiplyExact(params.rawSize.x, params.rawSize.y);
        for (ImageFrame f : frames) {
            if (f.width != params.rawSize.x || f.height != params.rawSize.y || f.buffer == null ||
                    !f.buffer.isDirect() || f.packedBits < 0 || f.packedBits > 16 ||
                    (f.packedBits == 0 && f.buffer.capacity() != 2L * pixels) ||
                    (f.packedBits != 0 && (f.fp16 || f.buffer.capacity() < (pixels * (long)f.packedBits + 7) / 8)))
                return false;
        }
        System.loadLibrary("ncnnMl");
        if (tuning.enableAdaptiveNoise) ImageNoiseEstimator.ensureLoaded();
        double s = 0, o = 0;
        for (Pair<Double,Double> n : params.noiseModeler.baseModel) { s += n.first; o += n.second; }
        boolean success = false;
        try {
            long prepareNs = android.os.SystemClock.elapsedRealtimeNanos() - prepareStart;
            String nativeStages = mergeWithTunables(params.rawSize.x, params.rawSize.y, params.cfaPattern, params.whiteLevel, params.blackLevel,
                    s/3, o/3, params.binned,
                    (float)PhotonCamera.getSettings().mergeStrength, tuning.pack(),
                    PhotonCamera.getAppContext().getCacheDir().getAbsolutePath(), PhotonCamera.getAppContext().getAssets());
            params.mergeStages = String.format(java.util.Locale.US, " javaSetup=%.1f", prepareNs / 1e6) + nativeStages;
            Log.d("CaptureTiming", "Vulkan merge wall ms (" + frames.size() + " frames)" + params.mergeStages);
            success = true;
            return true;
        } finally {
            if (!success) {
                if (bayer != null) Allocator.free(bayer);
                releaseKernels();
            }
        }
    }

    private native String mergeWithTunables(int w, int h, int cfa, int white, float[] black, double s, double o,
            boolean binned, float strength, double[] tunables, String cache, AssetManager assets);
    private static native void add(long burst, ByteBuffer raw, int bits, boolean fp16, float exposure,
            int iso, int x, int y, boolean binned, float[] homography);

    private void collect(long burst) {
        ImageFrame ref = frames.get(0);
        for (ImageFrame frame : frames) {
            float[] h = useGyro && frame != ref ? GyroAlignment.between(ref, frame, params) : null;
            add(burst, frame.buffer, frame.packedBits, frame.fp16, frame.pair.layerMpy,
                    frame.pair.iso, frame.cropOriginX, frame.cropOriginY, frame.binned,
                    h == null ? null : GyroAlignment.columnMajor(h));
            consumed = true;
            frame.close();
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
