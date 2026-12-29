package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.Assert.*;

public class PreviewLutTest {
    private final PreviewLut lut = new PreviewLut();
    private final ByteBuffer rgba = ByteBuffer.allocateDirect(1025);
    private final int[] dsp = bands(0, 0, 0);

    // Equal populations in two bands separated by 80 empty bins.
    private static int[] bands(int red, int green, int blue) {
        int[] shifts = {red, green, blue};
        int[] counts = new int[768];
        for (int c = 0; c < 3; c++) {
            int base = c * 256 + shifts[c];
            Arrays.fill(counts, base + 40, base + 88, 800);
            Arrays.fill(counts, base + 168, base + 216, 800);
        }
        return counts;
    }

    private int value(int x, int channel) {
        return rgba.get(x * 4 + channel) & 255;
    }

    @Test public void equalGappedHistogramsAreIdentityAndWritesAreAbsolute() {
        rgba.position(19);
        rgba.put(1024, (byte) 77);
        assertTrue(lut.update(1, dsp, dsp.clone(), rgba));
        assertEquals(19, rgba.position());
        assertEquals(77, rgba.get(1024));
        for (int x = 0; x < 256; x++) {
            for (int c = 0; c < 3; c++) assertEquals(x, value(x, c));
            assertEquals(255, value(x, 3));
        }
    }

    @Test public void independentChannelShiftsContinueAcrossGaps() {
        assertTrue(lut.update(1, dsp, bands(24, 0, -18), rgba));
        for (int x = 64; x <= 190; x++) {
            assertEquals(x + 24, value(x, 0));
            assertEquals(x, value(x, 1));
            assertEquals(x - 18, value(x, 2));
        }
    }

    @Test public void matchesQuantilesNotJustTheMean() {
        int[] uniform = new int[768], compressed = new int[768];
        Arrays.fill(uniform, 300);
        for (int c = 0; c < 3; c++) Arrays.fill(compressed, 256 * c + 64, 256 * c + 192, 600);
        assertTrue(lut.update(1, uniform, compressed, rgba));
        assertEquals(104, value(80, 0), 1);
        assertEquals(152, value(176, 0), 1);
    }

    @Test public void abruptTargetGapCannotCreateClippingOrSpikes() {
        int[] uniform = new int[768];
        Arrays.fill(uniform, 300);
        assertTrue(lut.update(1, uniform, bands(-32, 0, 32), rgba));
        for (int c = 0; c < 3; c++) {
            assertEquals(0, value(0, c));
            assertEquals(255, value(255, c));
            for (int x = 1; x < 255; x++) {
                int y = value(x, c);
                assertTrue(y > 0 && y < 255);
                assertTrue(Math.abs(y - x) <= 48);
                assertTrue(y >= value(x - 1, c) && y <= value(x - 1, c) + 2);
            }
        }
    }

    private static int[] fromQuantiles(int[][] points) {
        int[] bins = new int[3 * 256];
        int[] rank = {0, 10, 25, 50, 75, 90, 100};
        for (int c = 0; c < 3; c++) {
            for (int k = 1; k < rank.length; k++) {
                int start = points[k - 1][c], width = points[k][c] - start;
                int n = (rank[k] - rank[k - 1]) * 768;
                for (int i = 0; i < n; i++) bins[c * 256 + start + i * width / n]++;
            }
        }
        return bins;
    }

    @Test public void denseShadowsMatchDevelopedRgbWithoutGreenCast() {
        // Piecewise histograms through measured 10/25/50/75/90 percentiles.
        int[] system = fromQuantiles(new int[][] {
                {12, 8, 7}, {40, 37, 35}, {51, 48, 45}, {60, 57, 53},
                {131, 128, 116}, {154, 150, 141}, {245, 240, 233}});
        int[] raw = fromQuantiles(new int[][] {
                {8, 10, 5}, {53, 63, 33}, {78, 77, 62}, {105, 92, 93},
                {147, 146, 130}, {177, 167, 165}, {248, 245, 236}});
        assertTrue(lut.update(1, system, raw, rgba));
        assertEquals(105, value(60, 0), 6);
        assertEquals(92, value(57, 1), 5);
        assertEquals(93, value(53, 2), 9);
        assertEquals(147, value(131, 0), 3);
        assertEquals(130, value(116, 2), 3);
        for (int c = 0; c < 3; c++) {
            assertEquals(0, value(0, c));
            assertEquals(255, value(255, c));
            for (int x = 1; x <= 255; x++) {
                int y = value(x, c);
                assertTrue(y > 0 && (x == 255 || y < 255));
                assertTrue(Math.abs(y - x) <= 48);
                assertTrue(y >= value(x - 1, c) && y <= value(x - 1, c) + 3);
            }
        }
    }

    @Test public void badFramesLeaveTextureAndExpiryUntouched() {
        assertTrue(lut.update(1, dsp, dsp, rgba));
        int[] flat = new int[768];
        for (int i = 128; i < 768; i += 256) flat[i] = 76800;
        int[] bad = bands(10, 20, 30);
        bad[767] = -1;
        assertFalse(lut.update(2, dsp, bad, rgba));
        bad[767] = Integer.MAX_VALUE;
        assertFalse(lut.update(3, dsp, bad, rgba));
        assertFalse(lut.update(4, flat, dsp, rgba));
        assertFalse(lut.update(5, dsp, flat, rgba));
        assertFalse(lut.update(6, dsp, null, rgba));
        assertFalse(lut.update(7, new int[767], dsp, rgba));
        assertFalse(lut.update(8, dsp, dsp, ByteBuffer.allocate(1024)));
        assertFalse(lut.update(9, dsp, dsp, rgba.asReadOnlyBuffer()));
        assertFalse(lut.update(10, dsp, dsp, ByteBuffer.allocateDirect(1023)));
        for (int x = 0; x < 256; x++) {
            for (int c = 0; c < 3; c++) assertEquals(x, value(x, c));
        }
        assertFalse(lut.valid(350_000_002L));
    }

    @Test public void changedExposureIsCorrectedOnTheFirstMatchAtAnyCadence() {
        long stamp = 1;
        assertTrue(lut.update(stamp, dsp, dsp, rgba));
        for (long dt : new long[] { 8_000_000, 16_000_000, 33_000_000, 100_000_000 }) {
            stamp += dt;
            assertTrue(lut.update(stamp, bands(24, 0, -18), dsp, rgba));
            assertEquals(128, value(152, 0));
            assertEquals(128, value(110, 2));
            stamp += dt;
            assertTrue(lut.update(stamp, dsp, dsp, rgba));
            assertEquals(152, value(152, 0));
            assertEquals(110, value(110, 2));
        }
    }

    @Test public void stalePairsCannotReviveTextureAndResetAllowsANewClock() {
        assertFalse(lut.valid(0));
        assertFalse(lut.update(0, dsp, dsp, rgba));
        assertTrue(lut.update(100, dsp, bands(24, 0, 0), rgba));
        assertFalse(lut.update(100, dsp, dsp, rgba));
        assertFalse(lut.update(99, dsp, dsp, rgba));
        assertFalse(lut.valid(99));
        assertTrue(lut.valid(350_000_100L));
        assertFalse(lut.valid(400_000_100L));
        assertFalse(lut.update(101, dsp, dsp, rgba));
        assertEquals(152, value(128, 0));
        lut.reset();
        assertFalse(lut.valid(1));
        assertTrue(lut.update(1, dsp, dsp, rgba));
        assertEquals(128, value(128, 0));
    }
}
