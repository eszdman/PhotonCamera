package com.particlesdevs.photoncamera.processing;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.particlesdevs.photoncamera.util.Allocator;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class ImageFrameBinningTest {
    @Test public void paddedCameraFramesAreTightlyPackedForNativeMerge() {
        for (int format : new int[]{android.graphics.ImageFormat.RAW_SENSOR, android.graphics.ImageFormat.RAW10}) {
            int stride = 16;
            int rowBytes = format == android.graphics.ImageFormat.RAW10 ? 5 : 8;
            ByteBuffer sensor = ByteBuffer.allocateDirect(stride + rowBytes).order(ByteOrder.nativeOrder());
            for (int row = 0; row < 2; row++) {
                for (int x = 0; x < 4; x++) {
                    int sample = 400 + 4 * row + x;
                    if (format == android.graphics.ImageFormat.RAW10)
                        sensor.put(row * stride + x, (byte)(sample >> 2));
                    else sensor.putShort(row * stride + x * 2, (short)sample);
                }
                if (format == android.graphics.ImageFormat.RAW10) sensor.put(row * stride + 4, (byte)0xe4);
            }
            ImageFrame frame = new ImageFrame(sensor, format, 4, stride, 0, stride * 2, 0, false);
            try {
                assertEquals(16, frame.buffer.capacity());
                frame.buffer.order(ByteOrder.nativeOrder());
                for (int i = 0; i < 8; ++i) assertEquals(400 + i, frame.buffer.getShort(2 * i));
            } finally {
                frame.close();
            }
        }
    }

    @Test
    public void binnedCapture_retainsModeAndPacksFourTapRangeExactly() {
        ByteBuffer sensor = ByteBuffer.allocateDirect(8 * 8 * 2).order(ByteOrder.nativeOrder());
        for (int i = 0; i < 8 * 8; i++) sensor.putShort((short) 400);
        sensor.rewind();
        boolean previousMode = Allocator.binning;
        ImageFrame frame = null;
        try {
            // The buffer's mode is explicit, regardless of the live global setting.
            Allocator.binning = false;
            frame = new ImageFrame(sensor, android.graphics.ImageFormat.RAW_SENSOR,
                    8, 16, 0, sensor.capacity(), 0, true);
            frame.width = frame.height = 4;
            assertTrue(frame.binned);
            ImageFrame.packBurstAtArrival(frame, 1023, true);
            assertEquals(12, frame.packedBits);
            ByteBuffer pixels = ByteBuffer.allocateDirect(4 * 4 * 2).order(ByteOrder.nativeOrder());
            Allocator.unpack16(pixels, frame.buffer, 16, frame.packedBits);
            for (int i = 0; i < 16; i++) assertEquals(1600, pixels.getShort(i * 2) & 0xffff);
        } finally {
            if (frame != null && frame.buffer != null) Allocator.free(frame.buffer);
            Allocator.binning = previousMode;
        }
    }
}
