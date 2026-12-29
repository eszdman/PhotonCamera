package com.particlesdevs.photoncamera.processing;

import android.media.Image;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CameraImageReader.Frame;
import com.particlesdevs.photoncamera.util.Log;

public class RAW16Saver extends DefaultSaver{
    private static final String TAG = "RAW16Saver";
    public RAW16Saver(ProcessingEventsListener processingEventsListener) {
        super(processingEventsListener);
    }

    @Override
    public void addImage(Frame frame) {
        boolean handedOff = false;
        try {
            switch (PhotonCamera.getSettings().selectedMode) {
                case RAWVIDEO:
                    Log.d(TAG, "rawvideoaddImage: " + this + " " + mRawVideoProcessor);
                    handedOff = true;
                    mRawVideoProcessor.videoCycle(frame);
                    break;
                case UNLIMITED:
                    Log.d(TAG, "unlimitedaddImage: " + this + " " + mUnlimitedProcessor);
                    mUnlimitedProcessor.unlimitedCycle(frame.image());
                    break;
                default:
                    Log.d(TAG, "start buffer size:" + IMAGE_BUFFER.size());
                    Image image = frame.image();
                    int white = PhotonCamera.getSettings().getActiveFrameCount() > 1
                            ? ImageFrame.burstWhiteLevel(image.getFormat()) : 0;
                    ImageFrame arrived = getFrame(image, white);
                    if (arrived != null) IMAGE_BUFFER.add(arrived);
            }
        } finally {
            if (!handedOff) frame.close();
            bufferLock = false;
        }
    }
}
