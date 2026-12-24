package com.particlesdevs.photoncamera.processing.parameters;

import com.particlesdevs.photoncamera.api.CameraMode;
import com.particlesdevs.photoncamera.app.PhotonCamera;


public class FrameNumberSelector {
    public static int frameCount;
    public static int throwCount;

    private static int estimate(int frames, int divisor) {
        double light = Math.exp(1.3595 + 1.0020 * PhotonCamera.getCaptureController().mPreviewIso
                / IsoExpoSelector.getISOAnalog());
        return Math.min(Math.max((int) (light / divisor * frames), Math.min(8, frames)), frames);
    }

    /** Do not change the processing counters while the previous shot is merging. */
    public static int getZslFrames() {
        int frames = PhotonCamera.getSettings().getActiveFrameCount();
        return PhotonCamera.getSettings().DebugData ? frames : estimate(frames, 9);
    }

    public static int getFrames() {
        int frames = PhotonCamera.getSettings().getActiveFrameCount();
        frameCount = estimate(frames, 9);
        CameraMode mode = PhotonCamera.getSettings().selectedMode;
        if (mode == CameraMode.UNLIMITED || mode == CameraMode.RAWVIDEO) frameCount = -1;
        if (PhotonCamera.getSettings().DebugData) frameCount = frames;
        throwCount = frameCount - estimate(frames, 14);
        return frameCount;
    }
}
