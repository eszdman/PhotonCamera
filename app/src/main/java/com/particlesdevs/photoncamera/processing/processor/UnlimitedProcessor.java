package com.particlesdevs.photoncamera.processing.processor;

import com.particlesdevs.photoncamera.processing.encoder.NativeJpeg;
import android.graphics.Bitmap;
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
import com.particlesdevs.photoncamera.processing.opengl.postpipeline.PostPipeline;
import com.particlesdevs.photoncamera.processing.opengl.GLTexture;
import com.particlesdevs.photoncamera.processing.opengl.scripts.AverageParams;
import com.particlesdevs.photoncamera.processing.opengl.scripts.AverageRaw;
import com.particlesdevs.photoncamera.processing.parameters.FrameNumberSelector;
import com.particlesdevs.photoncamera.processing.parameters.IsoExpoSelector;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.processing.ultrahdr.GainMapComputer;
import com.particlesdevs.photoncamera.processing.ultrahdr.UltraHdrEncoder;
import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.util.Log;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.file.Paths;

public class UnlimitedProcessor extends ProcessorBase {
    private static final String TAG = "UnlimitedProcessor";
    public static int unlimitedCounter = 1;
    private static boolean unlimitedEnd = false;

    private AverageRaw averageRaw;
    private boolean lock = false;
    private boolean fillParams = false;

    /* config */
    private int saveRAW;

    private Parameters parameters;

    public UnlimitedProcessor(ProcessingEventsListener processingEventsListener) {
        super(processingEventsListener);
    }

    public void configure(int saveRAW) {
        this.saveRAW = saveRAW;
    }

    public void unlimitedStart(Path dngFile, Path jpgFile, ParseExif.ExifData exifData,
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
        unlimitedEnd = false;
        lock = false;
        this.callback = callback;
        parameters = new Parameters();
        fillParams = false;
    }

    public void unlimitedCycle(Image image) {
        /*if (lock) {
            image.close();
            return;
        }*/
        int width = image.getPlanes()[0].getRowStride() / image.getPlanes()[0].getPixelStride();
        int height = image.getHeight();
        if(!fillParams){
            parameters.FillConstParameters(characteristics, new Point(width, height));
            parameters.FillDynamicParameters(captureResult, captureRequest, IsoExpoSelector.fullpairs.get(0).iso);
            parameters.cameraRotation = this.cameraRotation;
            ParseExif.syncWithParameters(exifData, parameters);
            fillParams = true;
        }
        long mergeStartNs = SystemClock.elapsedRealtimeNanos();
        if (averageRaw == null) {
            averageRaw = new AverageRaw(parameters.rawSize, "UnlimitedAvr");
        }
        averageRaw.additionalParams = new AverageParams(null, image.getPlanes()[0].getBuffer(), parameters);
        averageRaw.Run();
        parameters.mergeTimeNs += SystemClock.elapsedRealtimeNanos() - mergeStartNs;
        unlimitedCounter++;
        /*
        if (unlimitedEnd) {
            unlimitedEnd = false;
            lock = true;
            FrameNumberSelector.frameCount = unlimitedCounter;
            parameters.noiseModeler.computeStackingNoiseModel();
            unlimitedCounter = 0;
            try {
                processUnlimited(image);
            } catch (Exception e) {
                callback.onFailed();
                processingEventsListener.onProcessingError("Unlimited Processing Failed!");
                e.printStackTrace();
            }
        }*/
    }

    private void processUnlimited() {
        try (NativeJpeg jpeg = new NativeJpeg()) {
            processUnlimited(jpeg);
        }
    }

    private void processUnlimited(NativeJpeg jpeg) {
        callback.onStarted();
//        parameters.path = ImageSaver.jpgFilePathToSave.getAbsolutePath();
        processingEventsListener.onProcessingStarted("Unlimited");
        Allocator.resetPeakMemory();
        GLTexture.resetPeakVram();
        long mergeStartNs = SystemClock.elapsedRealtimeNanos();
        averageRaw.FinalScript();
        ByteBuffer unlimitedBuffer = averageRaw.Output;
        averageRaw.close();
        parameters.mergeTimeNs += SystemClock.elapsedRealtimeNanos() - mergeStartNs;
        averageRaw = null;
        Allocator.logStage(TAG, "unlimited-start " + parameters.rawSize.x + "x" + parameters.rawSize.y);

        IncreaseWLBL(parameters);

        int saveMode = ImageFormatConfig.resolve(saveRAW, PhotonCamera.getSettings().isHeicSave());
        boolean useHeic = ImageFormatConfig.usesHeic(saveMode);
        if (useHeic && !HeicSupport.isHeicEncodeSupported()) {
            Log.e(TAG, "HEIC save mode on unsupported device; JPEG fallback");
            useHeic = false;
        }
        if (ImageFormatConfig.savesRaw(saveMode)) {

            processingEventsListener.onProcessingFinished("Unlimited rawSaver Processing Finished");
            unlimitedBuffer.position(0);

            boolean imageSaved = ImageSaver.Util.saveStackedRaw(dngFile, unlimitedBuffer, parameters);

            processingEventsListener.notifyImageSavedStatus(imageSaved, dngFile);
            if (ImageFormatConfig.isRawOnly(saveMode)) {
                processingEventsListener.onProcessingFinished("Unlimited RAW Processing Finished");
                Allocator.free(unlimitedBuffer);
                Allocator.logStage(TAG, "raw-only-exit");
                callback.onFinished();
                return;
            }
        }

        // PostPipeline consumes normalized fp16 raw; IncreaseWLBL above set
        // wl = FAKE_WL / black = 0, so this is a plain v/65535 conversion.
        PhotonCamera.awaitVulkanPipelines();
        long renderStartNs = SystemClock.elapsedRealtimeNanos();
        {
            ByteBuffer unlimitedF16 = Allocator.createF16(unlimitedBuffer,
                    parameters.rawSize.x, parameters.rawSize.y,
                    parameters.whiteLevel, parameters.blackLevel);
            Allocator.free(unlimitedBuffer);
            unlimitedBuffer = unlimitedF16;
        }


        PostPipeline pipeline = new PostPipeline();
        Bitmap bitmap = pipeline.runCapture(unlimitedBuffer, parameters, useHeic ? null : jpeg);
        parameters.postProcessingTimeNs = SystemClock.elapsedRealtimeNanos() - renderStartNs;

        // The stacked RAW frame is dead once it has been rendered - free it
        // before the memory-heavy Ultra HDR gain-map pass (it previously
        // leaked entirely). PostPipeline frees it inside the render once its
        // last GL consumer has uploaded it; only free here if that never ran.
        if (!pipeline.isStackFrameReleased()) {
            Allocator.free(unlimitedBuffer);
        }
        unlimitedBuffer = null;
        Allocator.logStage(TAG, "post-raw-free");
        // Same deterministic collection as HdrxProcessor (pipeline garbage
        // would otherwise ride into the gain-map/encode peak on GC timing).
        System.gc();

        PostPipeline.GainMapRaw gm = null;
        if (!jpeg.isReady() && PhotonCamera.getSettings().ultraHdr) {
            long gainMapStartNs = SystemClock.elapsedRealtimeNanos();
            try {
                gm = pipeline.RunHDRGainMap(parameters, bitmap, GainMapComputer.SCALE);
            } catch (Exception e) {
                Log.e("UnlimitedProcessor", "Ultra HDR gain-map pass failed, falling back to SDR JPEG", e);
            } finally {
                parameters.postProcessingTimeNs += SystemClock.elapsedRealtimeNanos() - gainMapStartNs;
            }
        }

        processingEventsListener.onProcessingFinished("Unlimited JPG Processing Finished");
        Allocator.logStage(TAG, "post-gainmap");
        if (PhotonCamera.DEBUG) {
            parameters.peakVramMB = GLTexture.getPeakVramMB();
            parameters.peakMemoryMB = Allocator.getPeakMemoryMB();
        }
        exifData.setRenderedProcessing(parameters, useHeic);
        if (PhotonCamera.DEBUG) {
            Log.d(TAG, parameters.processingTimeDescription()
                    + " PeakVram=" + parameters.peakVramMB
                    + "MB PeakMemory=" + parameters.peakMemoryMB + "MB");
        }
        imageFile = Paths.get(imageFile.toAbsolutePath() + (useHeic ? ".heic" : ".jpg"));
        StillEncoder.Result still = StillEncoder.encodeStill(
                imageFile, bitmap, gm, exifData, useHeic, jpeg);
        boolean imageSaved = still.saved;
        imageFile = still.file;

        processingEventsListener.notifyImageSavedStatus(imageSaved, imageFile);

        pipeline.close();

        Allocator.logStage(TAG, "unlimited-end");
        callback.onFinished();

    }

    public void unlimitedEnd() {
        unlimitedEnd = false;
        lock = true;
        FrameNumberSelector.frameCount = unlimitedCounter;
        parameters.noiseModeler.computeStackingNoiseModel();
        unlimitedCounter = 1;
        try {
            processUnlimited();
        } catch (Exception e) {
            callback.onFailed();
            processingEventsListener.onProcessingError("Unlimited Processing Failed!");
            e.printStackTrace();
        }
    }
}
