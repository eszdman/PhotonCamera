package com.particlesdevs.photoncamera.processing;

import android.media.Image;
import com.particlesdevs.photoncamera.util.Log;

import com.particlesdevs.photoncamera.app.PhotonCamera;

public class RAW16Saver extends DefaultSaver{
    private static final String TAG = "RAW16Saver";
    public RAW16Saver(ProcessingEventsListener processingEventsListener) {
        super(processingEventsListener);
    }

    public void addImage(Image image) {
        switch (PhotonCamera.getSettings().selectedMode) {
            case RAWVIDEO:
                Log.d(TAG, "rawvideoaddImage: " + this + " " + mRawVideoProcessor);
                mRawVideoProcessor.videoCycle(image);
                //image.close();
                bufferLock = false;
                break;
            case UNLIMITED:
                Log.d(TAG, "unlimitedaddImage: " + this + " " + mUnlimitedProcessor);
                try {
                    mUnlimitedProcessor.unlimitedCycle(image);
                } finally {
                    image.close();
                    bufferLock = false;
                }
                break;
            default:
                Log.d(TAG, "start buffer size:" + IMAGE_BUFFER.size());
                try {
                    int white = PhotonCamera.getSettings().getActiveFrameCount() > 1
                            ? ImageFrame.burstWhiteLevel(image.getFormat()) : 0;
                    ImageFrame arrived = getFrame(image, white);
                    if (arrived != null) IMAGE_BUFFER.add(arrived);
                } finally {
                    image.close();
                    bufferLock = false;
                }
        }
    }
}
