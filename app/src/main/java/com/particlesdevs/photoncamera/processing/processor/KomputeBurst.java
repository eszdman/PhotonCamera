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
import com.particlesdevs.photoncamera.settings.HotPixelStore;
import com.particlesdevs.photoncamera.settings.TunableSettingsAdapter;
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
    ByteBuffer bayer;
    private ByteBuffer kernels;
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
                    tuning,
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
            boolean binned, double[] tunables, String cache, AssetManager assets, Object replayDiagnostics);
    private static native void add(long burst, ByteBuffer raw, int bits, boolean fp16, float exposure,
            int iso, long exposureNs, int x, int y, boolean binned, float[] homography, short[] rawSamples);

    // Called once by the native merge, not on the ImageReader thread.
    private void logRawProbe(String summary) {
        Log.d("RawProbe", "anchor=" + frames.get(0).timestamp + " " + summary);
    }

    private String hotPixelDirectory() {
        ImageFrame ref = frames.get(0);
        return HotPixelStore.profileDirectory(params.physicalID, ref.sourceWidth, ref.sourceHeight);
    }

    private void collect(long burst, boolean useGyro) {
        ImageFrame ref = frames.get(0);
        // Packed frames are borrowed by native code as spans (zero-copy);
        // their buffers must stay alive until the burst finishes, so collect
        // never closes frames -- merge()'s finally block does.
        for (ImageFrame frame : frames) {
            float[] h = useGyro && frame != ref ? GyroAlignment.between(ref, frame, params) : null;
            add(burst, frame.buffer, frame.packedBits, frame.fp16, frame.pair.layerMpy,
                    frame.pair.iso, frame.pair.exposure, frame.cropOriginX, frame.cropOriginY, frame.binned,
                    h == null ? null : GyroAlignment.columnMajor(h), frame.rawSamples);
        }
    }

    private double[] calibration(boolean commit, double s, double o, float confidence) {
        DynamicNoiseStore store = DynamicNoiseStore.dynamicNoiseStore;
        ImageFrame reference = frames.get(0);
        // A dropped result may have borrowed the last AE pair. Never train on it.
        if (reference.frameGyro == null || !reference.frameGyro.hasSensorExposure()) return null;
        DynamicNoiseStore.NoiseEstimate n = commit
                ? store.commitAndGet(params.noiseProfile(), reference.pair.iso,
                        s, o, reference.pair.exposure / 1e9, confidence)
                : store.getEstimate(params.noiseProfile(), reference.pair.iso);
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
        if (kernels == null) return;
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
