package com.particlesdevs.photoncamera.gallery.effects;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TileColorInfillTest {
    private final float[] xs = new float[64];
    private final float[] ys = new float[64];
    private final int[] colors = new int[64];

    @Test public void twoPhotosCoverTallViewportWithoutNearestColorRegions() {
        xs[0] = 105.5f;
        xs[1] = 322.5f;
        ys[0] = ys[1] = 514.5f;
        colors[0] = 0xffff0000;
        colors[1] = 0xff0000ff;
        float radius = 211 * 0.65f;
        int count = TileColorInfill.append(xs, ys, colors, 2, 64, 1080, 409, 2408, radius);

        assertEquals(105.5f, xs[0], 0f);
        assertEquals(514.5f, ys[1], 0f);
        assertEquals(0xffff0000, colors[0]);
        assertEquals(0xff0000ff, colors[1]);
        for (int i = 2; i < count; i++) {
            assertTrue((colors[i] & 0xff0000) != 0);
            assertTrue((colors[i] & 0x0000ff) != 0);
        }
        // Even the bottom corners must stay well inside the shader's four-radius cutoff.
        for (int row = 0; row <= 100; row++) {
            for (int col = 0; col <= 50; col++) {
                float x = col * 1080f / 50;
                float y = 409 + row * (2408 - 409f) / 100;
                double nearest = Double.POSITIVE_INFINITY;
                for (int i = 0; i < count; i++) {
                    nearest = Math.min(nearest, Math.hypot(x - xs[i], y - ys[i]));
                }
                assertTrue(nearest < 3 * radius);
            }
        }
    }

    @Test public void emptyGalleryStaysEmptyAndSingleBlackPhotoStaysBlack() {
        assertEquals(0, TileColorInfill.append(xs, ys, colors, 0, 64, 500, 0, 900, 65));
        xs[0] = ys[0] = 50;
        colors[0] = 0xff000000;
        int count = TileColorInfill.append(xs, ys, colors, 1, 64, 500, 0, 900, 65);
        assertTrue(count > 1);
        for (int i = 1; i < count; i++) assertEquals(0xff000000, colors[i]);
    }

    @Test public void fullGridNeedsNoInfill() {
        for (int i = 0; i < 50; i++) {
            xs[i] = (i % 5) * 100 + 50;
            ys[i] = (i / 5) * 100 + 50;
        }
        assertEquals(50, TileColorInfill.append(xs, ys, colors, 50, 64, 500, 0, 1000, 65));
    }

    @Test public void budgetOnlyLimitsSyntheticSamples() {
        assertEquals(32, TileColorInfill.append(xs, ys, colors, 2, 32, 500, 0, 1600, 65));
        assertEquals(40, TileColorInfill.append(xs, ys, colors, 40, 32, 500, 0, 1600, 65));
    }
}
