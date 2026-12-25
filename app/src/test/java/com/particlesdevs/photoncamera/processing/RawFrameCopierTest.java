package com.particlesdevs.photoncamera.processing;

import android.graphics.ImageFormat;
import android.media.Image;

import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.ZoomController;
import com.particlesdevs.photoncamera.util.Allocator;

import org.junit.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class RawFrameCopierTest {
    private final Image image = mock(Image.class);
    private final ByteBuffer buffer = ByteBuffer.allocate(1);

    public RawFrameCopierTest() {
        Image.Plane plane = mock(Image.Plane.class);
        when(plane.getBuffer()).thenReturn(buffer);
        when(plane.getRowStride()).thenReturn(8192);
        when(plane.getPixelStride()).thenReturn(2);
        when(image.getPlanes()).thenReturn(new Image.Plane[]{plane});
        when(image.getFormat()).thenReturn(ImageFormat.RAW_SENSOR);
        when(image.getWidth()).thenReturn(4000);
        when(image.getHeight()).thenReturn(3000);
        when(image.getTimestamp()).thenReturn(123L);
    }

    @Test public void aspectCropUsesPaddedRowsAndPreservesBayerPhase() {
        checkRows(true, true, false, 374, 2250);
        checkRows(true, false, true, 0, 2248);
        checkRows(false, true, true, 0, 3000);
    }

    private void checkRows(boolean wide, boolean center, boolean binning, int top, int height) {
        Settings settings = new Settings();
        settings.aspect169 = wide;
        // Intercept the native copy at the ImageFrame boundary on the host JVM.
        try (MockedStatic<PhotonCamera> camera = mockStatic(PhotonCamera.class);
             MockedStatic<ImageFrame> frames = mockStatic(ImageFrame.class);
             MockedConstruction<ImageFrame> copies = mockConstruction(ImageFrame.class, (frame, call) -> {
                 assertFalse(Thread.holdsLock(Allocator.class));
                 assertEquals(Arrays.asList(buffer, ImageFormat.RAW_SENSOR, 4000, 8192,
                         top * 8192, height * 8192, 3, binning, 4095), call.arguments());
             })) {
            camera.when(PhotonCamera::getSettings).thenReturn(settings);
            frames.when(ImageFrame::cfaPatternFromSensor).thenReturn(3);
            ImageFrame frame = RawFrameCopier.copy(image, null, binning, center, 4095);
            assertSame(copies.constructed().get(0), frame);
            assertEquals(4000, frame.sourceWidth);
            assertEquals(3000, frame.sourceHeight);
            assertEquals(123L, frame.timestamp);
            verify(image, never()).close();
        }
    }

    @Test public void zoomUsesSuppliedCropInsteadOfAspectCrop() {
        ZoomController.CropRegion crop = new ZoomController.CropRegion(1000, 750, 2000, 1500, 4000, 3000);
        ImageFrame zoomed = mock(ImageFrame.class);
        try (MockedStatic<ImageFrame> frames = mockStatic(ImageFrame.class)) {
            frames.when(() -> ImageFrame.fromCrop(buffer, ImageFormat.RAW_SENSOR, 4000, 3000,
                    8192, 2, crop, true, 0, 1023)).thenReturn(zoomed);
            assertSame(zoomed, RawFrameCopier.copy(image, crop, true, true, 1023));
            assertEquals(123L, zoomed.timestamp);
            verify(image, never()).close();
        }
    }
}
