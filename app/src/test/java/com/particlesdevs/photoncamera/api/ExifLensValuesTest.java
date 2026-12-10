package com.particlesdevs.photoncamera.api;

import org.junit.Test;

import static org.junit.Assert.*;

public class ExifLensValuesTest {
    @Test public void repairsTinyDngTruncationToTheOriginalCaptureValues() {
        assertEquals("1.9", ExifLensValues.repair("1.899999", false));
        assertEquals("870/100", ExifLensValues.repair("8699999/1000000", true));
    }

    @Test public void preservesRealFinerPrecisionAndMissingValues() {
        assertEquals("3.125", ExifLensValues.repair("3.125", false));
        assertEquals("12345678/1000000", ExifLensValues.repair("12345678/1000000", true));
        assertEquals("87/10", ExifLensValues.repair("87/10", true));
        assertNull(ExifLensValues.repair(null, false));
    }

    @Test public void tinyDngWritesCleanRationalsFromCamera2Floats() {
        // Simulate TinyDNG's fixed denominator and truncating cast.
        assertEquals(1_900_000, (long) (ExifLensValues.forTinyDng(1.9f) * 1_000_000));
        assertEquals(8_700_000, (long) (ExifLensValues.forTinyDng(8.7f) * 1_000_000));
        assertEquals(12_345_678, (long) (ExifLensValues.forTinyDng(12.345678) * 1_000_000));
    }
}
