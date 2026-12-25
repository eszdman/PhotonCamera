package com.particlesdevs.photoncamera.processing;

import android.media.Image;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.ZoomController;

/** Copies RAW camera planes without taking ownership of the source image. */
public final class RawFrameCopier {
    private RawFrameCopier() {}

    /**
     * A non-null zoom crop takes precedence over the 16:9 setting. Otherwise,
     * centerCrop selects centered rather than top-aligned rows for 16:9.
     * The caller must close the image, including on failure.
     */
    public static ImageFrame copy(Image image, ZoomController.CropRegion crop, boolean binning,
                                  boolean centerCrop, int burstWhiteLevel) {
        Image.Plane plane = image.getPlanes()[0];
        int rowStride = plane.getRowStride();
        int width = image.getWidth();
        int sourceHeight = image.getHeight();
        int capacity = Math.multiplyExact(rowStride, sourceHeight);
        ImageFrame frame;
        if (crop != null) {
            frame = ImageFrame.fromCrop(plane.getBuffer(), image.getFormat(), width, sourceHeight,
                    rowStride, plane.getPixelStride(), crop, binning,
                    ImageFrame.cfaPatternFromSensor(), burstWhiteLevel);
            if (frame == null) return null;
        } else {
            int offset = 0;
            if (PhotonCamera.getSettings().aspect169 && width > sourceHeight) {
                // Preserve Bayer phase and complete quads after optional binning.
                int height = Math.min(sourceHeight, width * 9 / 16) & (binning ? ~3 : ~1);
                if (centerCrop) {
                    int top = ((sourceHeight - height) / 2) & ~1;
                    offset = rowStride * top;
                }
                capacity = rowStride * height;
            }
            frame = new ImageFrame(plane.getBuffer(), image.getFormat(), width, rowStride,
                    offset, capacity, ImageFrame.cfaPatternFromSensor(), binning, burstWhiteLevel);
            frame.sourceWidth = width;
            frame.sourceHeight = sourceHeight;
        }
        frame.timestamp = image.getTimestamp();
        return frame;
    }
}
