package com.particlesdevs.photoncamera.processing.processor;

import com.particlesdevs.photoncamera.processing.encoder.NativeJpeg;
import android.graphics.Point;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.media.Image;
import android.os.SystemClock;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.ImageSaver;
import com.particlesdevs.photoncamera.processing.ProcessingEventsListener;
import com.particlesdevs.photoncamera.processing.encoder.HeicSupport;
import com.particlesdevs.photoncamera.processing.encoder.ImageFormatConfig;
import com.particlesdevs.photoncamera.processing.encoder.StillEncoder;
import com.particlesdevs.photoncamera.processing.postpipeline.PostPipeline;
import com.particlesdevs.photoncamera.processing.parameters.FrameNumberSelector;
import com.particlesdevs.photoncamera.processing.parameters.IsoExpoSelector;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.util.Log;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.file.Paths;

public class UnlimitedProcessor extends ProcessorBase {
    private static final String TAG = "UnlimitedProcessor";
    private UnlimitedRaw stack;
    private int frameCount;
    private boolean capturing;

    /* config */
    private int saveRAW;

    private Parameters parameters;

    public UnlimitedProcessor(ProcessingEventsListener processingEventsListener) {
        super(processingEventsListener);
    }

    public void configure(int saveRAW) {
        this.saveRAW = saveRAW;
    }

    public synchronized void unlimitedStart(Path dngFile, Path jpgFile, ParseExif.ExifData exifData,
                               CameraCharacteristics characteristics,
                               CaptureResult captureResult,
                               CaptureRequest captureRequest,
                               int cameraRotation,
                               ProcessingCallback callback) {
        this.dngFile = dngFile;
        this.imageFile = jpgFile;
        this.exifData = exifData;
        this.characteristics = characteristics;
        this.captureResult = captureResult;
        this.cameraRotation = cameraRotation;
        this.captureRequest = captureRequest;
        closeStack();
        capturing = true;
        frameCount = 0;
        this.callback = callback;
        parameters = new Parameters();
    }

    public synchronized void unlimitedCycle(Image image) {
        if (!capturing) return;
        try {
            int width = image.getWidth(), height = image.getHeight();
            if (stack == null) {
                parameters.FillConstParameters(characteristics, new Point(width, height));
                parameters.FillDynamicParameters(captureResult, captureRequest, IsoExpoSelector.fullpairs.get(0).iso);
                parameters.cameraRotation = cameraRotation;
                ParseExif.syncWithParameters(exifData, parameters);
                stack = new UnlimitedRaw(parameters);
            }
            long start = SystemClock.elapsedRealtimeNanos();
            Image.Plane plane = image.getPlanes()[0];
            frameCount = stack.add(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride(),
                    image.getFormat(), width, height);
            parameters.mergeTimeNs += SystemClock.elapsedRealtimeNanos() - start;
        } catch (RuntimeException | LinkageError e) {
            capturing = false;
            closeStack();
            fail(e);
        }
    }

    private void closeStack() {
        if (stack != null) {
            stack.close();
            stack = null;
        }
    }

    private void fail(Throwable e) {
        Log.e(TAG, "Unlimited RAW failed", e);
        callback.onFailed();
        processingEventsListener.onProcessingError("Unlimited processing failed: " + e.getMessage());
    }

    private void processUnlimited() {
        try (NativeJpeg jpeg = new NativeJpeg()) {
            processUnlimited(jpeg);
        }
    }

    private void processUnlimited(NativeJpeg jpeg) {
        callback.onStarted();
        processingEventsListener.onProcessingStarted("Unlimited");
        Allocator.resetPeakMemory();
        int saveMode = ImageFormatConfig.resolve(saveRAW, PhotonCamera.getSettings().isHeicSave());
        boolean useHeic = ImageFormatConfig.usesHeic(saveMode);
        if (useHeic && !HeicSupport.isHeicEncodeSupported()) {
            Log.e(TAG, "HEIC save mode on unsupported device; JPEG fallback");
            useHeic = false;
        }
        long mergeStartNs = SystemClock.elapsedRealtimeNanos();
        int bytes = Math.multiplyExact(Math.multiplyExact(parameters.rawSize.x, parameters.rawSize.y), Short.BYTES);
        ByteBuffer unlimitedBuffer = Allocator.allocate(bytes);
        if (unlimitedBuffer == null) throw new IllegalStateException("Could not allocate Unlimited RAW output");
        ByteBuffer unlimitedF16;
        try {
            stack.finish(unlimitedBuffer);
            closeStack();
            parameters.mergeTimeNs += SystemClock.elapsedRealtimeNanos() - mergeStartNs;
            IncreaseWLBL(parameters);
            if (ImageFormatConfig.savesRaw(saveMode)) {
                boolean saved = ImageSaver.Util.saveStackedRaw(dngFile, unlimitedBuffer, parameters);
                processingEventsListener.notifyImageSavedStatus(saved, dngFile);
                if (ImageFormatConfig.isRawOnly(saveMode)) {
                    processingEventsListener.onProcessingFinished("Unlimited RAW Processing Finished");
                    callback.onFinished();
                    return;
                }
            }
            unlimitedF16 = Allocator.createF16(unlimitedBuffer, parameters.rawSize.x, parameters.rawSize.y,
                    parameters.whiteLevel, parameters.blackLevel);
            if (unlimitedF16 == null) throw new IllegalStateException("Could not normalize Unlimited RAW output");
        } finally {
            Allocator.free(unlimitedBuffer);
        }
        long renderStartNs;
        PostPipeline.Result rendered;
        try (PostPipeline pipeline = new PostPipeline()) {
            PhotonCamera.awaitVulkanPipelines();
            renderStartNs = SystemClock.elapsedRealtimeNanos();
            rendered = pipeline.runCapture(unlimitedF16, parameters, useHeic ? null : jpeg);
        } finally {
            Allocator.free(unlimitedF16);
        }
        parameters.postProcessingTimeNs = SystemClock.elapsedRealtimeNanos() - renderStartNs;
        Allocator.logStage(TAG, "post-raw-free");
        processingEventsListener.onProcessingFinished("Unlimited JPG Processing Finished");
        if (PhotonCamera.DEBUG) {
            parameters.peakMemoryMB = Allocator.getPeakMemoryMB();
        }
        exifData.setRenderedProcessing(parameters, useHeic);
        if (PhotonCamera.DEBUG) {
            Log.d(TAG, parameters.processingTimeDescription()
                    + " PeakMemory=" + parameters.peakMemoryMB + "MB");
        }
        imageFile = Paths.get(imageFile.toAbsolutePath() + (useHeic ? ".heic" : ".jpg"));
        StillEncoder.Result still = StillEncoder.encodeStill(
                imageFile, rendered.base, rendered.gainMap, exifData, useHeic, jpeg);
        boolean imageSaved = still.saved;
        imageFile = still.file;

        processingEventsListener.notifyImageSavedStatus(imageSaved, imageFile);

        Allocator.logStage(TAG, "unlimited-end");
        callback.onFinished();

    }

    public synchronized void unlimitedEnd() {
        if (!capturing) return;
        capturing = false;
        try {
            if (frameCount == 0) throw new IllegalStateException("No Unlimited RAW frames received");
            FrameNumberSelector.frameCount = frameCount;
            parameters.noiseModeler.computeStackingNoiseModel(frameCount);
            processUnlimited();
        } catch (RuntimeException | LinkageError e) {
            fail(e);
        } finally {
            closeStack();
        }
    }
}
