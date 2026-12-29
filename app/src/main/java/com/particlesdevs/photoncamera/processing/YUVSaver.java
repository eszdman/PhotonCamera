package com.particlesdevs.photoncamera.processing;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CameraImageReader.Frame;
import com.particlesdevs.photoncamera.util.Log;

public class YUVSaver extends DefaultSaver{
    private static final String TAG = "YUVSaver";
    public YUVSaver(ProcessingEventsListener processingEventsListener) {
        super(processingEventsListener);
    }

    @Override
    public void addImage(Frame frame) {
        try (frame) {
            Log.d(TAG, "start buffersize:" + IMAGE_BUFFER.size());
            IMAGE_BUFFER.add(getFrame(frame.image()));
        }
        if (IMAGE_BUFFER.size() == PhotonCamera.getCaptureController().mMeasuredFrameCnt && PhotonCamera.getSettings().getActiveFrameCount() != 1) {
            IMAGE_BUFFER.clear();
        }
        if (PhotonCamera.getSettings().getActiveFrameCount() == 1) {
            IMAGE_BUFFER.clear();
            processingEventsListener.onProcessingFinished("YUV: Single Frame, Not Processed!");
        }
    }
}
