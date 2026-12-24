package com.particlesdevs.photoncamera.processing;

import org.junit.Test;

import static org.junit.Assert.*;

public class ZslImagePathTest {
    @Test public void shotsWithinOneSecondHaveDistinctStemsAndValidArchiveDates() {
        String first = ImagePath.zslStem(1_800_000_000_123L);
        String second = ImagePath.zslStem(1_800_000_000_234L);
        assertNotEquals(first, second);
        assertTrue(first.endsWith("_123"));
        String date = ImagePath.captureDateTime(first);
        assertNotNull(date);
        assertEquals(date, ImagePath.archiveCaptureDateTime(first + "_burst.craw"));
        assertEquals(date, ImagePath.archiveCaptureDateTime(second + "_burst.zip"));
        assertEquals(date, ImagePath.captureDateTime(first.substring(0, first.length() - 4)));
    }
}
