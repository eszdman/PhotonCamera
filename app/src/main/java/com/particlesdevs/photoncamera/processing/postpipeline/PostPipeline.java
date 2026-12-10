package com.particlesdevs.photoncamera.processing.postpipeline;

import android.graphics.Point;
import android.os.SystemClock;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.processing.render.Parameters;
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

    /** Borrows the normalized FP16 input until the synchronous render returns. */
    public void runCapture(ByteBuffer input, Parameters parameters, NativeFrame frame) {
        java.util.Objects.requireNonNull(frame, "frame");
        PhotonCamera.awaitVulkanPipelines();
        long start = SystemClock.elapsedRealtimeNanos();
        boolean zoomed = PhotonCamera.getCaptureController() != null
                && PhotonCamera.getCaptureController().zoomController.isZoomed();
        try {
            NativePost shot = new NativePost(this, parameters, PhotonCamera.getSettings().aspect169 && !zoomed);
            long metadataNs = SystemClock.elapsedRealtimeNanos() - start;
            shot.run(input, kernelParams, frame);
            parameters.postProcessingTimeNs = shot.postProcessingNs;
            parameters.postStages = String.format(Locale.US, " javaMetadata=%.1f loadAssets=%.1f",
                    metadataNs / 1e6, shot.prepareAssetsNs / 1e6) + shot.wallStages;
            parameters.postGpuStages = shot.gpuStages;
            Log.d("CaptureTiming", "Vulkan post wall ms" + parameters.postStages);
            if (!shot.gpuStages.isEmpty()) Log.d("CaptureTiming", "Vulkan post GPU ms" + shot.gpuStages);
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
