package com.particlesdevs.photoncamera.processing.processor;

import android.graphics.ImageFormat;
import android.graphics.Point;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class UnlimitedRawDeviceTest {
    private static Parameters sensor(int width, int height, int cfa) {
        Parameters p = new Parameters();
        p.rawSize = new Point(width, height);
        p.blackLevel = new float[]{0, 4, 8, 12};
        p.whiteLevel = 1000;
        p.whitePoint = new float[]{0.5f, 1f, 0.75f};
        p.cfaPattern = (byte)cfa;
        return p;
    }

    @Test public void includesFirstAndLastFramesAndIgnoresRowPadding() {
        ByteBuffer plane = ByteBuffer.allocateDirect(13).order(ByteOrder.nativeOrder());
        ByteBuffer output = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder());
        plane.position(1);
        for (int cfa = 0; cfa < 4; ++cfa) {
            Parameters p = sensor(2, 2, cfa);
            try (UnlimitedRaw stack = new UnlimitedRaw(p)) {
                for (int frame = 0; frame < 65; ++frame) {
                    // Only the first and last frames contribute. Both clip at the per-site white point.
                    short raw = (short)(frame == 0 || frame == 64 ? 1023 : 0);
                    for (int row = 0; row < 2; row++) {
                        plane.putShort(1 + row * 8, raw);
                        plane.putShort(3 + row * 8, raw);
                    }
                    assertEquals(frame + 1, stack.add(plane, 8, 2, ImageFormat.RAW_SENSOR, 2, 2));
                }
                stack.finish(output);
                int[][] colors = {{0,1,1,2}, {1,0,2,1}, {1,2,0,1}, {2,1,1,0}};
                for (int site = 0; site < 4; ++site) {
                    int expected = (int)(2 * 65535.0 * p.whitePoint[colors[cfa][site]] / 65);
                    assertEquals(expected, output.getShort(2 * site) & 0xffff);
                }
            }
        }
    }

    @Test public void decodesCameraRaw10AndRejectsTruncatedLastRow() {
        Parameters p = sensor(4, 2, 0);
        ByteBuffer packed = ByteBuffer.allocateDirect(13);
        ByteBuffer output = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder());
        int[] samples = {77, 214, 383, 480, 105, 306, 431, 508};
        for (int row = 0; row < 2; ++row) {
            int low = 0;
            for (int x = 0; x < 4; ++x) {
                int sample = samples[row * 4 + x];
                packed.put(row * 8 + x, (byte)(sample >> 2));
                low |= (sample & 3) << (2 * x);
            }
            packed.put(row * 8 + 4, (byte)low);
        }
        try (UnlimitedRaw stack = new UnlimitedRaw(p)) {
            packed.limit(12);
            try {
                stack.add(packed, 8, 0, ImageFormat.RAW10, 4, 2);
                fail("Truncated RAW10 input accepted");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("stride"));
            }
            packed.limit(13);
            assertEquals(1, stack.add(packed, 8, 0, ImageFormat.RAW10, 4, 2));
            stack.finish(output);
            for (int i = 0; i < samples.length; ++i) {
                float black = p.blackLevel[2 * (i / 4) + (i & 1)];
                int expected = (int)((samples[i] - black) * 65535.0 / (p.whiteLevel - black));
                assertEquals(expected, output.getShort(i * 2) & 0xffff);
            }
        }
    }
}
