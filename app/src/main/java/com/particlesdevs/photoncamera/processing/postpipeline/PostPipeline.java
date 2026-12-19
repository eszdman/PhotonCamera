package com.particlesdevs.photoncamera.processing.postpipeline;

import android.graphics.Point;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.util.Log;

import java.nio.ByteBuffer;
import java.nio.ShortBuffer;

public final class PostPipeline implements AutoCloseable {
    public ShortBuffer kernelParams;
    public Point kernelParamsSize;
    public float kernelSigma;
    /** Native allocation backing the kernel map transferred from burst merge. */
    public ByteBuffer kernelParamsBase;

    static int renderRotation(int cameraRotation, boolean mirror) {
        // Both Vulkan passes mirror sensor Y. For 0/180 this would flip the
        // output vertically; a half turn converts it to a horizontal mirror.
        return mirror && cameraRotation % 180 == 0 ? (cameraRotation + 180) % 360 : cameraRotation;
    }

    /** Borrows the normalized FP16 input until the synchronous render returns. */
    public void runCapture(ByteBuffer input, Parameters parameters, NativeFrame frame) {
        java.util.Objects.requireNonNull(frame, "frame");
        PhotonCamera.awaitVulkanPipelines();
        boolean zoomed = PhotonCamera.getCaptureController() != null
                && PhotonCamera.getCaptureController().zoomController.isZoomed();
        try {
            NativePost shot = new NativePost(this, parameters, PhotonCamera.getSettings().aspect169 && !zoomed);
            shot.run(input, kernelParams, frame);
            parameters.postProcessingTimeNs = shot.postProcessingNs;
            parameters.postStages = shot.wallStages;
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
