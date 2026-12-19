package com.particlesdevs.photoncamera.util;

import android.graphics.ImageFormat;

/** Public Bayer ImageReader layouts, independent of the logical capture format. */
public final class RawFormat {
    // ImageFormat.RAW14 on newer SDKs. Probe the camera, not the OS version.
    public static final int RAW14 = 0x2c;

    private RawFormat() {}

    /** Zero for unpacked RAW_SENSOR and non-Bayer formats. */
    public static int packedBits(int format) {
        switch (format) {
            case ImageFormat.RAW10: return 10;
            case ImageFormat.RAW12: return 12;
            case RAW14: return 14;
            default: return 0;
        }
    }

    /** Camera2 may still report RAW_SENSOR levels when a narrower stream is forced.
     * Convert those levels to the unshifted sample domain before overrides and binning. */
    public static int adjustLevels(int format, int white, float[] black) {
        int bits = packedBits(format);
        if (bits == 0 || white < (1 << bits)) return white;
        int shift = Integer.SIZE - Integer.numberOfLeadingZeros(white) - bits;
        for (int i = 0; i < black.length; i++) black[i] /= 1 << shift;
        return white >> shift;
    }

    public static boolean isRaw(int format) {
        return format == ImageFormat.RAW_SENSOR || packedBits(format) != 0;
    }
}
