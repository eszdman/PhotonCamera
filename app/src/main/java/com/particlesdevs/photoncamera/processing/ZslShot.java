package com.particlesdevs.photoncamera.processing;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;

import com.particlesdevs.photoncamera.api.CameraMode;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CaptureController;
import com.particlesdevs.photoncamera.control.GyroBurst;
import com.particlesdevs.photoncamera.processing.parameters.FrameNumberSelector;
import com.particlesdevs.photoncamera.processing.processor.HdrxProcessor;
import com.particlesdevs.photoncamera.settings.TunableInjector;

import java.util.ArrayList;
import java.util.HashMap;

/** A copied burst owns its native buffers until encoding finishes. Never stage it
 * in the shared ImageReader IMAGE_BUFFER or use the next shot's metadata. */
public final class ZslShot extends SaverImplementation implements Runnable, AutoCloseable {
    private final CameraCharacteristics characteristics;
    private final CaptureResult result;
    private final CaptureRequest request;
    private final int rotation;
    private final long captureTimeMs;
    private final int rawSaver;
    public final ArrayList<ImageFrame> frames = new ArrayList<>();
    public final ArrayList<GyroBurst> motion = new ArrayList<>();
    public final HashMap<Long, Double> exposures = new HashMap<>();

    public ZslShot(ProcessingEventsListener listener, CameraCharacteristics characteristics,
                   CaptureResult result, CaptureRequest request, int rotation, long captureTimeMs) {
        super(listener);
        this.characteristics = characteristics;
        this.result = result;
        this.request = request;
        this.rotation = rotation;
        this.captureTimeMs = captureTimeMs;
        rawSaver = PhotonCamera.getSettings().rawSaver;
    }

    public long retainedBytes() {
        long bytes = 0;
        for (ImageFrame frame : frames) bytes += frame.buffer.capacity();
        return bytes;
    }

    @Override public void run() {
        try {
            FrameNumberSelector.frameCount = frames.size();
            FrameNumberSelector.throwCount = 0;
            TunableInjector.inject(ImageSaver.SETTINGS);
            String stem = ImagePath.zslStem(captureTimeMs);
            HdrxProcessor processor = new HdrxProcessor(processingEventsListener);
            processor.configure(rawSaver, CameraMode.MOTION);
            processor.start(ImagePath.imageFilePath(stem, "dng"), ImagePath.imageFilePath(stem, ""),
                    ParseExif.parse(result, request, rotation, captureTimeMs), motion, frames,
                    exposures, CaptureController.RAW_FORMAT, rotation, characteristics, result,
                    request, processingCallback);
        } finally {
            close();
        }
    }

    @Override public void close() {
        // The merge normally consumes these. Also cover early failures and rejected shots.
        for (ImageFrame frame : frames) frame.close();
        frames.clear();
    }
}
