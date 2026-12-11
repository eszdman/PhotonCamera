package com.particlesdevs.photoncamera.gallery;

import android.graphics.Bitmap;
import com.particlesdevs.photoncamera.processing.postpipeline.GalleryHistogram;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;

/** Checks the app's JNI binding against the gallery's original 3×3 sampling lattice. */
public class GalleryHistogramTest {
    private static void check(int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            int[] row = new int[width];
            int[] expected = new int[768];
            for (int y = 0; y < height; ++y) {
                for (int x = 0; x < width; ++x) {
                    int r = (x + y) & 255, g = (7 * x + 13 * y) & 255, b = (x ^ y) & 255;
                    row[x] = 0xff000000 | r << 16 | g << 8 | b;
                    if (x % 3 == 0 && y % 3 == 0) {
                        ++expected[r]; ++expected[256 + g]; ++expected[512 + b];
                    }
                }
                bitmap.setPixels(row, 0, width, 0, y, width, 1);
            }
            assertArrayEquals(expected, GalleryHistogram.compute(bitmap, 256));
        } finally {
            bitmap.recycle();
        }
    }

    @Test public void serialCountsOddEdgesAndUsesRgbOrder() { check(17, 31); }
    @Test public void parallelCountsPartialFinalStripe() { check(2053, 2051); }
}
