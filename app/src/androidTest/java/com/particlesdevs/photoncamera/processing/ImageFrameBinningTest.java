package com.particlesdevs.photoncamera.processing;

import android.graphics.ImageFormat;
import android.graphics.Rect;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.util.RawFormat;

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

    @Test public void burstInputsMatchCameraBytesIncludingZoomAndPartialLastStride() {
        checkCameraPlane(ImageFormat.RAW10, 10);
        checkCameraPlane(ImageFormat.RAW12, 12);
        checkCameraPlane(RawFormat.RAW14, 14);
    }

    private static void checkCameraPlane(int cameraFormat, int bits) {
        final int width = 24, height = 8, stride = 64;
        int white = (1 << bits) - 1;
        assertEquals(white, ImageFrame.burstWhiteLevel(cameraFormat));
        ByteBuffer camera = ByteBuffer.allocateDirect((height - 1) * stride + width * bits / 8);
        ByteBuffer sensor = ByteBuffer.allocateDirect((height - 1) * stride + width * 2).order(ByteOrder.nativeOrder());
        int group = bits == 12 ? 2 : 4;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int sample = ((y * width + x) * 173 + 3) & white;
                sensor.putShort(y * stride + x * 2, (short)sample);
                int base = y * stride + x / group * (group * bits / 8);
                camera.put(base + x % group, (byte)(sample >> (bits - 8)));
                for (int bit = 0; bit < bits - 8; ++bit) {
                    int laneBit = (x % group) * (bits - 8) + bit;
                    int index = base + group + laneBit / 8;
                    camera.put(index, (byte)(camera.get(index) | (((sample >> bit) & 1) << (laneBit % 8))));
                }
            }
        }
        boolean previous = Allocator.binning;
        try {
            for (int format : new int[]{cameraFormat, ImageFormat.RAW_SENSOR}) {
                boolean packedInput = format == cameraFormat;
                ByteBuffer source = packedInput ? camera : sensor;
                for (int origin : new int[]{0, 4}) {
                    for (int level : new int[]{0, white}) {
                        ImageFrame frame = origin == 0
                                ? new ImageFrame(source, format, width, stride, 0, stride * height, 0, false, level)
                                : ImageFrame.fromCrop(source, format, width, height, stride, packedInput ? 0 : 2,
                                        new Rect(origin, origin, width, height), false, 0, level);
                        try {
                            assertEquals(origin, frame.cropOriginX);
                            assertEquals(origin, frame.cropOriginY);
                            boolean packed = level != 0 && (packedInput || bits <= 12);
                            assertEquals(packed ? bits : 0, frame.packedBits);
                            int rowBytes = frame.width * (packed ? bits : 16) / 8;
                            assertEquals(rowBytes * frame.height, frame.buffer.capacity());
                            ByteBuffer decoded = frame.buffer;
                            if (packed) {
                                for (int y = 0; y < frame.height; y++)
                                    for (int i = 0; i < rowBytes; i++)
                                        assertEquals(camera.get((y + origin) * stride + origin * bits / 8 + i),
                                                frame.buffer.get(y * rowBytes + i));
                                decoded = ByteBuffer.allocateDirect(frame.width * frame.height * 2);
                                Allocator.unpack16(decoded, frame.buffer, frame.width * frame.height, bits);
                            }
                            decoded.order(ByteOrder.nativeOrder());
                            for (int i = 0; i < frame.width * frame.height; i++)
                                assertEquals(sensor.getShort((origin + i / frame.width) * stride +
                                        (origin + i % frame.width) * 2), decoded.getShort(i * 2));
                            if (level == 0) {
                                ImageFrame.packBurstAtArrival(frame, white, true);
                                assertEquals(bits <= 12 ? bits : 0, frame.packedBits);
                            }
                        } finally {
                            frame.close();
                        }
                    }
                }
            }
        } finally {
            Allocator.binning = previous;
        }
    }

    @Test public void highPrecisionSumsAndOverflowStayUnpacked() {
        for (int format : new int[]{ImageFormat.RAW12, RawFormat.RAW14}) {
            int bits = RawFormat.packedBits(format);
            int stride = 8 * bits / 8;
            ByteBuffer plane = ByteBuffer.allocateDirect(stride * 8);
            for (int i = 0; i < plane.capacity(); ++i) plane.put(i, (byte)0xff);
            int white = (1 << bits) - 1;
            ImageFrame frame = new ImageFrame(plane, format, 8, stride, 0, plane.capacity(), 0, true, white);
            try {
                assertEquals(0, frame.packedBits);
                frame.buffer.order(ByteOrder.nativeOrder());
                for (int i = 0; i < 16; ++i) assertEquals(white * 4, frame.buffer.getShort(i * 2) & 0xffff);
            } finally {
                frame.close();
            }
        }
        ByteBuffer plane = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());
        plane.putShort(254, (short)4096);
        ImageFrame frame = new ImageFrame(plane, ImageFormat.RAW_SENSOR, 16, 32, 0, 256, 0, false, 4095);
        try {
            ImageFrame.packBurstAtArrival(frame, 4095, true);
            assertEquals(0, frame.packedBits);
            assertEquals(4096, frame.buffer.order(ByteOrder.nativeOrder()).getShort(254));
        } finally {
            frame.close();
        }
    }

    @Test public void burstPreservesHigherSensorCodesAndBinnedRaw10Sums() {
        ByteBuffer sensor = ByteBuffer.allocateDirect(128).order(ByteOrder.nativeOrder());
        sensor.putShort(126, (short)4095);
        for (int white : new int[]{1023, 4095}) {
            ImageFrame frame = new ImageFrame(sensor, ImageFormat.RAW_SENSOR, 8, 16, 0, 128, 0, false, white);
            try {
                assertEquals(white == 1023 ? 0 : 12, frame.packedBits);
                ByteBuffer decoded = frame.buffer;
                if (frame.packedBits != 0) {
                    decoded = ByteBuffer.allocateDirect(128);
                    Allocator.unpack16(decoded, frame.buffer, 64, frame.packedBits);
                }
                assertEquals(4095, decoded.order(ByteOrder.nativeOrder()).getShort(126));
            } finally {
                frame.close();
            }
        }
        ByteBuffer raw10 = ByteBuffer.allocateDirect(80);
        for (int i = 0; i < 80; i++) raw10.put(i, (byte)0xff);
        ImageFrame binned = new ImageFrame(raw10, ImageFormat.RAW10, 8, 10, 0, 80, 0, true, 1023);
        try {
            assertEquals(12, binned.packedBits);
            ByteBuffer decoded = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder());
            Allocator.unpack16(decoded, binned.buffer, 16, 12);
            for (int i = 0; i < 16; i++) assertEquals(4092, decoded.getShort(2 * i));
        } finally {
            binned.close();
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
