package com.particlesdevs.photoncamera.processing.ml;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Random;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class ImageNoiseEstimatorTest {
    private static FloatBuffer guide(int count) {
        return ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    @Test public void blackGuideReturnsPositiveFallbackAndZeroConfidence() {
        ImageNoiseEstimator.Prediction out = ImageNoiseEstimator.predict(guide(256 * 128), 253, 128, 256, 1);
        assertTrue(out.shot > 0 && Float.isFinite(out.shot) && out.offset > 0 && Float.isFinite(out.offset));
        assertEquals(0f, out.confidence, 0f);
        assertFalse(out.covered);
    }

    @Test public void paddingAndExposureDoNotChangeImageEstimate() {
        int width = 253, stride = 256, height = 128;
        FloatBuffer tight = guide(width * height), padded = guide(stride * height);
        Random rng = new Random(7);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double b = .002 + .35 * x / width;
                float value = (float)Math.sqrt(Math.max(0, b + rng.nextGaussian() * Math.sqrt((2e-4*b+1e-6)/4)));
                tight.put(value);
                padded.put(value * .5f);
            }
            for (int x = width; x < stride; x++) padded.put(Float.NaN);
        }
        tight.rewind();
        padded.rewind();
        ImageNoiseEstimator.Prediction actual = ImageNoiseEstimator.predict(padded, width, height, stride, 4);
        ImageNoiseEstimator.Prediction expected = ImageNoiseEstimator.predict(tight, width, height, width, 1);
        assertEquals(expected.shot, actual.shot, 1e-10f);
        assertEquals(expected.offset, actual.offset, 1e-12f);
        assertEquals(expected.confidence, actual.confidence, 1e-6f);
        // Reference from results/image-only-confidence/estimator.pt on this seeded guide.
        assertEquals(1.39550434e-4f, actual.shot, 3e-8f);
        assertEquals(4.03401556e-7f, actual.offset, 1e-10f);
        assertEquals(.7334120f, actual.confidence, 2e-4f);
        assertTrue(actual.covered);
    }
}
