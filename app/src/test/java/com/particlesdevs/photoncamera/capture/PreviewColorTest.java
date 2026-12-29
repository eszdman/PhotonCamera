package com.particlesdevs.photoncamera.capture;

import com.particlesdevs.photoncamera.processing.render.Converter;

import org.junit.Test;

import static org.junit.Assert.*;

public class PreviewColorTest {
    private static final float[] IDENTITY = {1,0,0, 0,1,0, 0,0,1};
    private final PreviewColor color = new PreviewColor(null);

    @Test public void missingMetadataStartsWithIdentityAndReusesArrays() {
        float[] m = color.matrix(null);
        assertArrayEquals(IDENTITY, m, 0);
        assertArrayEquals(new float[]{1,1,1}, color.gains(), 0);
        assertSame(m, color.matrix(null));
        assertSame(color.gains(), color.gains());
    }

    @Test public void manualAndAutoAgreeAndBalancedCcmGetsWhiteBalanceExactlyOnce() {
        float[] gains = color.gains();
        assertTrue(color.setGains(4, 1, 3, 8)); // Average greens, remove common exposure gain.
        assertArrayEquals(new float[]{2,1,4}, gains, 0);
        assertTrue(color.setNeutral(2, 4, 1));
        assertArrayEquals(new float[]{2,1,4}, gains, 0);
        float[] ccm = {3,-1,0, 0,3,1, -1,1,2};
        assertTrue(PreviewColor.normalizeRows(ccm));
        color.applyBalanced(ccm);
        assertArrayEquals(new float[]{3,-.5f,0, 0,.75f,1, -1,.5f,4}, color.matrix(null), 0);
        assertWhite(new float[]{.5f,1,.25f});
    }

    @Test public void singleForwardMatrixBalancesWithoutApplyingSensorGainsTwice() {
        float[] neutral = {.5f,1,.75f};
        color.setNeutral(neutral[0], neutral[1], neutral[2]);
        float[] forward = {.6f,.3f,.1f, .25f,.7f,.05f, .02f,.1f,.88f};
        float[] original = forward.clone();
        assertTrue(color.applyProfile(new PreviewColor.Profile(0, null, null, forward), null));
        assertWhite(neutral);
        assertArrayEquals(original, forward, 0);
    }

    @Test public void dualIlluminantMatchesCaptureIncludingCalibrationAndMatrixOrder() {
        float[] neutral = {1,1,.6f};
        float[] cc1 = {1.1f,0,0, 0,1,0, 0,0,.95f}, cc2 = {.9f,0,0, 0,1,0, 0,0,1.05f};
        float[] cm1 = {1.1f,-.2f,.1f, -.1f,1.2f,-.1f, 0,-.4f,1.4f}, cm2 = {12,-1,-1, -2,11,1, 1,-3,12};
        float[] fm1 = {7,2,1, 3,6,1, 1,2,7}, fm2 = {6,3,1, 2,7,1, 0,1,9};
        float[] camera = new float[9], display = new float[9], expected = new float[9];
        double f = Converter.interpolateColor(17, 21, cc1, cc2, cm1, cm2, fm1, fm2, neutral, camera, display);
        assertTrue(f > .5 && f < .6);
        Converter.multiply(display, camera, expected);
        PreviewColor.Profile a = new PreviewColor.Profile(2856, cc1, cm1, fm1);
        PreviewColor.Profile b = new PreviewColor.Profile(6504, cc2, cm2, fm2);
        color.setNeutral(1, 1, .6f);
        assertTrue(color.applyProfile(a, b));
        // Preview folds XYZ D50 straight into sRGB, avoiding capture's ProPhoto round trip.
        assertArrayEquals(expected, color.matrix(null), .001f);
        assertTrue(color.applyProfile(b, a));
        assertArrayEquals(expected, color.matrix(null), .001f);
    }

    @Test public void malformedInputsCannotPoisonLastValidBalanceOrOutput() {
        color.setNeutral(.5f, 1, .25f);
        color.applyBalanced(IDENTITY);
        float[] old = color.matrix(null).clone();
        for (float bad : new float[]{0, -1, Float.NaN, Float.POSITIVE_INFINITY, Float.MIN_VALUE}) {
            assertFalse(color.setNeutral(bad, 1, .5f));
            assertFalse(color.setGains(2, bad, 1, 3));
        }
        assertFalse(color.setGains(1, 1, 1, 1000));
        assertArrayEquals(new float[]{2,1,4}, color.gains(), 0);
        float[] broken = {1,-1,0, 0,1,0, 0,0,1};
        assertFalse(PreviewColor.normalizeRows(broken));
        assertFalse(color.applyProfile(new PreviewColor.Profile(0, null, null, broken), null));
        assertFalse(color.applyProfile(new PreviewColor.Profile(0, new float[9], null, IDENTITY), null));
        assertArrayEquals(old, color.matrix(null), 0);
    }

    private void assertWhite(float[] sensorNeutral) {
        float[] mapped = new float[3];
        Converter.map(color.matrix(null), sensorNeutral, mapped);
        assertArrayEquals(new float[]{1,1,1}, mapped, .001f);
    }
}
