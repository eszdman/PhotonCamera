package com.particlesdevs.photoncamera.gallery.helper;

import org.junit.Test;

import static com.particlesdevs.photoncamera.gallery.helper.ThumbnailLoader.DngRotation.missing;
import static org.junit.Assert.assertEquals;

public class DngRotationTest {
    @Test public void correctsOnlyUnrotatedProviderThumbnails() {
        for (int degrees : new int[]{90, 270}) {
            assertEquals(degrees, missing(degrees, 4096, 3072, 585, 438));
            assertEquals(0, missing(degrees, 4096, 3072, 438, 585));
            assertEquals(degrees, missing(degrees, 3072, 4096, 438, 585));
            assertEquals(0, missing(degrees, 3072, 4096, 585, 438));
        }
    }

    @Test public void leavesAmbiguousAndUprightThumbnailsAlone() {
        assertEquals(0, missing(0, 4096, 3072, 585, 438));
        assertEquals(0, missing(180, 4096, 3072, 585, 438));
        assertEquals(0, missing(90, 4096, 3072, 256, 256));
        assertEquals(0, missing(90, 4096, 0, 585, 438));
        assertEquals(0, missing(90, 3072, 3072, 585, 438));
    }
}
