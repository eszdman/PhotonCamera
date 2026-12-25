package com.particlesdevs.photoncamera.processing;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;

import com.particlesdevs.photoncamera.api.CameraMode;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CaptureController;
import com.particlesdevs.photoncamera.processing.parameters.FrameNumberSelector;
import com.particlesdevs.photoncamera.settings.TunableInjector;

import java.util.ArrayList;
import java.util.HashMap;

/** A queued burst keeps the shutter time and settings from capture, not the next shot. */
public final class ZslShot extends SaverImplementation implements Runnable, AutoCloseable {
    public final RawBurst burst;
    private final long captureTimeMs;

    public ZslShot(ProcessingEventsListener listener, CameraCharacteristics characteristics,
                   CaptureResult result, CaptureRequest request, int rotation, long captureTimeMs) {
        super(listener);
        burst = new RawBurst(characteristics, result, request, rotation, CaptureController.RAW_FORMAT,
                CameraMode.MOTION, PhotonCamera.getSettings().rawSaver, new ArrayList<>(), new HashMap<>());
        this.captureTimeMs = captureTimeMs;
    }

    @Override public void run() {
        try {
            FrameNumberSelector.frameCount = burst.frames.size();
            FrameNumberSelector.throwCount = 0;
            TunableInjector.inject(ImageSaver.SETTINGS);
            String stem = ImagePath.zslStem(captureTimeMs);
            burst.save(this, ImagePath.imageFilePath(stem, "dng"), ImagePath.imageFilePath(stem, ""),
                    ParseExif.parse(burst.result, burst.request, burst.rotation, captureTimeMs));
        } finally {
            close();
        }
    }

    @Override public void close() {
        burst.close();
    }
}
