package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.Assert.*;

public class PreviewCubeTest {
    private final int[] dsp = new int[PreviewCube.STATS], raw = new int[PreviewCube.STATS];
    private final ByteBuffer cube = ByteBuffer.allocateDirect(PreviewCube.BYTES);
    private static final int FIRST = PreviewCube.HIST;

    public PreviewCubeTest() {
        Arrays.fill(dsp, 0, FIRST, 300);
        Arrays.fill(raw, 0, FIRST, 300);
    }

    private static int rgb(int r, int g, int b) { return r | g << 8 | b << 16; }
    private int red(int r, int g, int b) { return cube.get(4 * (r + 17 * g + 289 * b)) & 255; }

    @Test public void identityAndAxisOrderHoldAcrossTheEntireCube() {
        assertTrue(new PreviewCube().fit(1, dsp, raw, cube));
        int[] axis = {0, 4, 16, 33, 50, 67, 84, 101, 118, 136, 153, 170, 187, 204, 221, 238, 255};
        int offset = 0;
        for (int b : axis) for (int g : axis) for (int r : axis) {
            assertEquals(r, cube.get(offset++) & 255);
            assertEquals(g, cube.get(offset++) & 255);
            assertEquals(b, cube.get(offset++) & 255);
            assertEquals(255, cube.get(offset++) & 255);
        }
        assertEquals(0, cube.position());
        assertEquals(offset, cube.capacity());
    }

    @Test public void crossChannelEvidenceIsIndependentOfImagePosition() {
        for (int i = FIRST; i < dsp.length; i++) {
            int b = (i & 1) == 0 ? 33 : 204;
            dsp[i] = rgb(101, 84, b);
            raw[i] = rgb(b == 33 ? 81 : 121, 84, b);
        }
        assertTrue(new PreviewCube().fit(1, dsp, raw, cube));
        assertEquals(81, red(7, 6, 3), 1);
        assertEquals(121, red(7, 6, 13), 1);
        for (int[] samples : new int[][] {dsp, raw}) {
            for (int i = FIRST, j = samples.length - 1; i < j; i++, j--) {
                int t = samples[i]; samples[i] = samples[j]; samples[j] = t;
            }
        }
        ByteBuffer flipped = ByteBuffer.allocateDirect(PreviewCube.BYTES);
        assertTrue(new PreviewCube().fit(1, dsp, raw, flipped));
        assertEquals(cube, flipped);
    }

    @Test public void contradictoryTargetsForOneColorProduceOnlyOneAnswer() {
        Arrays.fill(dsp, FIRST, dsp.length, rgb(84, 84, 84));
        Arrays.fill(raw, FIRST, FIRST + 600, rgb(104, 84, 84));
        Arrays.fill(raw, FIRST + 600, raw.length, rgb(64, 84, 84));
        assertTrue(new PreviewCube().fit(1, dsp, raw, cube));
        assertEquals(84, red(6, 6, 6));
    }

    @Test public void oppositeColorCorrectionTakesEffectOnTheNextMatch() {
        PreviewCube fit = new PreviewCube();
        Arrays.fill(dsp, FIRST, dsp.length, rgb(84, 84, 84));
        Arrays.fill(raw, FIRST, raw.length, rgb(104, 84, 84));
        assertTrue(fit.fit(1, dsp, raw, cube));
        assertEquals(104, red(6, 6, 6));
        Arrays.fill(raw, FIRST, raw.length, rgb(64, 84, 84));
        assertTrue(fit.fit(33_000_001, dsp, raw, cube));
        assertEquals(64, red(6, 6, 6));
        ByteBuffer fresh = ByteBuffer.allocateDirect(PreviewCube.BYTES);
        assertTrue(new PreviewCube().fit(33_000_001, dsp, raw, fresh));
        assertEquals(fresh, cube);
    }
}
