package com.particlesdevs.photoncamera.processing;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;

import com.particlesdevs.photoncamera.processing.processor.RawVideoProcessor;
import com.particlesdevs.photoncamera.util.Log;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.control.GyroBurst;
import com.particlesdevs.photoncamera.processing.processor.UnlimitedProcessor;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.locks.LockSupport;

public class DefaultSaver extends SaverImplementation {
    private static final String TAG = "DefaultSaver";
    final UnlimitedProcessor mUnlimitedProcessor;
    final RawVideoProcessor mRawVideoProcessor;

    public DefaultSaver(ProcessingEventsListener processingEventsListener) {
        super(processingEventsListener);
        this.mUnlimitedProcessor = new UnlimitedProcessor(processingEventsListener);
        this.mRawVideoProcessor = new RawVideoProcessor(processingEventsListener);
    }

    public void runRaw(int imageFormat, CameraCharacteristics characteristics, CaptureResult captureResult, CaptureRequest captureRequest, ArrayList<GyroBurst> burstShakiness, int cameraRotation, HashMap<Long, Double> exposures) {
        super.runRaw(imageFormat, characteristics, captureResult,captureRequest, burstShakiness, cameraRotation, exposures);
        //Wait for one frame at least. Park (not spin): the producers are
        //camera threads that don't all notify, so wait/notify would risk a
        //missed wakeup; parking yields the core with identical semantics.
        Log.d(TAG, "Acquiring:" + IMAGE_BUFFER.size());
        while (bufferLock || IMAGE_BUFFER.isEmpty()) {
            LockSupport.parkNanos(100_000);
        }
        Log.d(TAG, "Acquired:" + IMAGE_BUFFER.size());
        bufferLock = true;
        Log.d(TAG,"Size:"+IMAGE_BUFFER.size());
        Path dngFile = ImagePath.newDNGFilePath();
        Path imageFile = ImagePath.newImageFilePath();
        RawBurst burst = new RawBurst(characteristics, captureResult, captureRequest, cameraRotation,
                imageFormat, PhotonCamera.getSettings().selectedMode, PhotonCamera.getSettings().rawSaver,
                burstShakiness, exposures);
        ArrayList<ImageFrame> imagebuffer = new ArrayList<>();
        for (int i = 0; i < frameCount; i++) {
            ImageFrame frame = IMAGE_BUFFER.get(i);
            if (frame != null && frame.buffer != null) burst.frames.add(frame);
        }
        for(int i = frameCount; i<IMAGE_BUFFER.size();i++){
            imagebuffer.add(IMAGE_BUFFER.get(i));
        }
        // Frames beyond frameCount are never merged: both capture paths
        // clear() this list before refilling, so anything retained here is
        // orphaned until GC (or heads the next burst with stale metadata).
        // Close deterministically instead (~122 MB per frame at 64 MP).
        // close() is idempotent; the merged set above is untouched.
        long tailBytes = 0;
        for (ImageFrame tail : imagebuffer) {
            if (tail != null && tail.buffer != null) {
                tailBytes += tail.buffer.capacity();
                tail.close();
            }
        }
        if (tailBytes > 0) {
            Log.d(TAG, "Closed tail frames: " + (tailBytes / 1048576) + "MB freed");
        }
        IMAGE_BUFFER.clear();
        IMAGE_BUFFER = imagebuffer;
        bufferLock = false;
        try (RawBurst owned = burst) {
            owned.save(this, dngFile, imageFile, ParseExif.parse(captureResult, captureRequest));
        }
    }

    public void processStart(int imageFormat, CameraCharacteristics characteristics, CaptureResult captureResult, CaptureRequest captureRequest, int cameraRotation) {
        super.processStart(imageFormat, characteristics, captureResult, captureRequest, cameraRotation);
        Path dngFile = ImagePath.newDNGFilePath();
        Path jpgFile = ImagePath.newImageFilePath();
        switch (PhotonCamera.getSettings().selectedMode) {
            case UNLIMITED:
                mUnlimitedProcessor.configure(PhotonCamera.getSettings().rawSaver);
                mUnlimitedProcessor.unlimitedStart(
                        dngFile,
                        jpgFile,
                        ParseExif.parse(captureResult, captureRequest),
                        characteristics,
                        captureResult,
                        captureRequest,
                        cameraRotation,
                        processingCallback
                );
                break;
            case RAWVIDEO:
                mRawVideoProcessor.videoStart(
                        ImagePath.getNewVideoFolderPath(),
                        ParseExif.parse(captureResult, captureRequest),
                        characteristics,
                        captureResult,
                        captureRequest,
                        cameraRotation,
                        processingCallback
                );
                break;
        }
    }

    public void videoCaptureResult(CaptureResult result) {
        mRawVideoProcessor.videoCaptureResult(result);
    }

    public void processEnd() {
        switch (PhotonCamera.getSettings().selectedMode){
            case UNLIMITED:
                mUnlimitedProcessor.unlimitedEnd();
                break;
            case RAWVIDEO:
                mRawVideoProcessor.videoEnd();
                break;
        }
    }
}
