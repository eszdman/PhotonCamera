package com.particlesdevs.photoncamera.processing.postpipeline;

import android.graphics.Bitmap;
import android.graphics.Point;
import android.os.Build;
import android.os.SystemClock;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.encoder.NativeJpeg;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.processing.ultrahdr.GainMapComputer;
import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.util.Log;

import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.Locale;

public final class PostPipeline implements AutoCloseable {
    public ShortBuffer kernelParams;
    public Point kernelParamsSize;
    public float kernelSigma;
    /** Native allocation backing the kernel map transferred from burst merge. */
    public ByteBuffer kernelParamsBase;

    public static final class Result {
        /** Both bitmaps are null when the JPEG encoder owns the native readback. */
        public final Bitmap base;
        public final Bitmap gainMap;

        private Result(Bitmap[] bitmaps) {
            base = bitmaps[0];
            gainMap = bitmaps[1];
        }
    }

    /** Borrows the normalized FP16 input until the synchronous render returns. */
    public Result runCapture(ByteBuffer input, Parameters parameters, NativeJpeg jpeg) {
        PhotonCamera.awaitVulkanPipelines();
        long start = SystemClock.elapsedRealtimeNanos();
        boolean zoomed = PhotonCamera.getCaptureController() != null
                && PhotonCamera.getCaptureController().zoomController.isZoomed();
        try {
            NativePost shot = new NativePost(this, parameters, PhotonCamera.getSettings().aspect169 && !zoomed);
            long metadataNs = SystemClock.elapsedRealtimeNanos() - start;
            Bitmap[] bitmaps = shot.run(input, kernelParams, GainMapComputer.SCALE,
                    Build.VERSION.SDK_INT >= 30 ? jpeg : null);
            parameters.postStages = String.format(Locale.US, " javaMetadata=%.1f loadAssets=%.1f",
                    metadataNs / 1e6, shot.prepareAssetsNs / 1e6) + shot.wallStages;
            parameters.postGpuStages = shot.gpuStages;
            Log.d("CaptureTiming", "Vulkan post wall ms" + parameters.postStages);
            if (!shot.gpuStages.isEmpty()) Log.d("CaptureTiming", "Vulkan post GPU ms" + shot.gpuStages);
            return new Result(bitmaps);
        } catch (LinkageError e) {
            throw new IllegalStateException("Could not load the Vulkan post renderer", e);
        }
    }

    @Override public void close() {
        if (kernelParamsBase != null) Allocator.free(kernelParamsBase);
        kernelParamsBase = null;
        kernelParams = null;
        kernelParamsSize = null;
    }
}
