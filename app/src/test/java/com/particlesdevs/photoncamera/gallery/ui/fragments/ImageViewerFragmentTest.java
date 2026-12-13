package com.particlesdevs.photoncamera.gallery.ui.fragments;

import org.junit.Test;

import static com.particlesdevs.photoncamera.gallery.ui.fragments.ImageViewerFragment.edgeTapTarget;
import static org.junit.Assert.assertEquals;

public class ImageViewerFragmentTest {
    @Test public void edgeTapsFollowPagerDirection() {
        assertEquals(0, edgeTapTarget(1, 3, 0.1f, false));
        assertEquals(2, edgeTapTarget(1, 3, 0.9f, false));
        assertEquals(2, edgeTapTarget(1, 3, 0.1f, true));
        assertEquals(0, edgeTapTarget(1, 3, 0.9f, true));
    }

    @Test public void centerAndNonTouchClicksKeepTheCurrentPhoto() {
        assertEquals(1, edgeTapTarget(1, 3, 0.5f, false));
        assertEquals(1, edgeTapTarget(1, 3, Float.NaN, false));
    }

    @Test public void stopsAtBothEnds() {
        assertEquals(0, edgeTapTarget(0, 3, 0f, false));
        assertEquals(2, edgeTapTarget(2, 3, 1f, false));
        assertEquals(0, edgeTapTarget(0, 1, 0.9f, false));
    }
}
