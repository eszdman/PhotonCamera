package com.particlesdevs.photoncamera.processing;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.media.Image;
import android.media.ImageReader;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CaptureController;
import com.particlesdevs.photoncamera.capture.ZoomController;
import com.particlesdevs.photoncamera.control.GyroBurst;
import com.particlesdevs.photoncamera.processing.processor.ProcessorBase;
import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.util.RawFormat;

import java.util.ArrayList;
import java.util.HashMap;

public class SaverImplementation {
    private static final String TAG = "SaverImplementation";
    public volatile boolean bufferLock = true;
    public volatile boolean newBurst = false;
    public static ArrayList<ImageFrame> IMAGE_BUFFER = new ArrayList<>();
    public int frameCount = 0;
    private int imageFormat;
    public final ProcessingEventsListener processingEventsListener;

    public ImageFrame getFrame(Image image) {
        return getFrame(image, 0);
    }

    protected ImageFrame getFrame(Image image, int burstWhiteLevel) {
        int format;
        try {
            format = image.getFormat();
        } catch (Exception e) {
            // This image is not valid, skip it
            return null;
        }
        boolean doBinning = PhotonCamera.getSettings().binning;
        boolean centerCrop = !ImageSaver.SETTINGS.cropType;
        if (RawFormat.isRaw(format)) {
            CaptureController controller = PhotonCamera.getCaptureController();
            if (controller != null && controller.zoomController.isZoomed()) {
                int width = image.getWidth();
                int height = image.getHeight();
                ZoomController.CropRegion crop = controller.zoomController.computeCropRegion(width, height);
                if (crop.width < width || crop.height < height) {
                    return RawFrameCopier.copy(image, crop, doBinning, centerCrop, burstWhiteLevel);
                }
            }
            // Keep the photo allocator lock out of parallel buffered copies.
            synchronized (Allocator.class) {
                Allocator.binning = doBinning;
                return RawFrameCopier.copy(image, null, doBinning, centerCrop, burstWhiteLevel);
            }
        }

        Image.Plane plane = image.getPlanes()[0];
        int capacity = plane.getBuffer().capacity();
        int rowStride = plane.getRowStride();
        int width = rowStride / plane.getPixelStride();
        int height = image.getHeight();
        int offset = 0;
        if (PhotonCamera.getSettings().aspect169 && width > height) {
            height = Math.min(height, width * 9 / 16);
            if (centerCrop) {
                int top = ((image.getHeight() - height) / 2) & ~1;
                offset = rowStride * top;
            }
            capacity = rowStride * height;
        }
        ImageFrame frame;
        synchronized (Allocator.class) {
            Allocator.binning = doBinning;
            frame = new ImageFrame(plane.getBuffer(), format, width, rowStride, offset, capacity,
                    ImageFrame.cfaPatternFromSensor(), doBinning, burstWhiteLevel);
        }
        frame.height = doBinning ? height / 2 : height;
        frame.sourceWidth = image.getWidth();
        frame.sourceHeight = image.getHeight();
        frame.timestamp = image.getTimestamp();
        return frame;
    }

    final ProcessorBase.ProcessingCallback processingCallback = new ProcessorBase.ProcessingCallback() {
        @Override
        public void onStarted() {
            CaptureController.isProcessing = true;
        }

        @Override
        public void onFailed() {
            onFinished();
        }

        @Override
        public void onFinished() {
            //clearImageReader(imageReader);
            CaptureController.isProcessing = false;
        }
    };
    public SaverImplementation(ProcessingEventsListener processingEventsListener){
        this.processingEventsListener = processingEventsListener;
    }

    public void addImage(Image image) {
        //image.close();
    }

    void addRAW10(Image image){
        //image.close();
    }
    protected void clearImageReader(ImageReader reader) {
        while (true) {
            try {
                reader.acquireNextImage().close();
            } catch (Exception ignored){
                break;
            }
        }
        //reader.close();
    }

    public void runRaw(int imageFormat, CameraCharacteristics characteristics, CaptureResult captureResult, CaptureRequest captureRequest, ArrayList<GyroBurst> burstShakiness, int cameraRotation, HashMap<Long, Double> exposures) {
        this.imageFormat = imageFormat;
    }
    public void processStart(int imageFormat, CameraCharacteristics characteristics, CaptureResult captureResult, CaptureRequest captureRequest, int cameraRotation) {
        this.imageFormat = imageFormat;
    }
    public void processEnd(){
    }
}
