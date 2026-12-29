package com.particlesdevs.photoncamera.processing;

import android.media.Image;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CameraImageReader.Frame;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

public class JPEGSaver extends DefaultSaver {
    private static final String TAG = "JPEGSaver";
    public JPEGSaver(ProcessingEventsListener processingEventsListener) {
        super(processingEventsListener);
    }

    @Override
    public void addImage(Frame frame) {
        try {
            Path jpgPath;
            try (frame) {
                Image image = frame.image();
                ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                IMAGE_BUFFER.add(getFrame(image));
                byte[] bytes = new byte[buffer.remaining()];
                if (IMAGE_BUFFER.size() == PhotonCamera.getCaptureController().mMeasuredFrameCnt && PhotonCamera.getSettings().getActiveFrameCount() != 1) {
                    jpgPath = ImagePath.newImageFilePath();
                    buffer.duplicate().get(bytes);
                    Files.write(jpgPath, bytes);
                    IMAGE_BUFFER.clear();
                }
                if (PhotonCamera.getSettings().getActiveFrameCount() != 1) return;
                jpgPath = ImagePath.newImageFilePath();
                IMAGE_BUFFER.clear();
                buffer.get(bytes);
                Files.write(jpgPath, bytes);
            }
            processingEventsListener.onProcessingFinished("JPEG: Single Frame, Not Processed!");
            processingEventsListener.notifyImageSavedStatus(true, jpgPath);
        } catch (IOException | NullPointerException e) {
            e.printStackTrace();
        }
    }
}
