package com.particlesdevs.photoncamera.api;

/** Keeps Camera2 float and TinyDNG rational noise out of aperture and focal-length tags. */
public final class ExifLensValues {
    private static final double TIFF_DENOMINATOR = 1_000_000.0;

    private ExifLensValues() {}

    private static long hundredthsIfClose(double value) {
        if (!Double.isFinite(value) || value <= 0 || value > 0xffff_ffffL) return 0;
        long hundredths = Math.round(value * 100);
        // Camera2 stores floats and TinyDNG truncates at six decimal places. Only
        // snap their rounding noise; preserve lenses with finer measured values.
        double tolerance = 1.01 / TIFF_DENOMINATOR + Math.ulp((float) value) / 2.0;
        return Math.abs(value - hundredths / 100.0) <= tolerance ? hundredths : 0;
    }

    public static String repair(String tag, boolean rational) {
        if (tag == null) return null;
        try {
            int slash = tag.indexOf('/');
            double value = slash < 0 ? Double.parseDouble(tag)
                    : Double.parseDouble(tag.substring(0, slash)) / Double.parseDouble(tag.substring(slash + 1));
            long hundredths = hundredthsIfClose(value);
            if (hundredths == 0 || value == hundredths / 100.0) return tag;
            if (rational) return hundredths + "/100";
            return Double.toString(hundredths / 100.0);
        } catch (NumberFormatException e) {
            return tag;
        }
    }

    /** TinyDNG truncates value * 1e6; put the intended numerator safely inside its bin. */
    public static double forTinyDng(double value) {
        if (!Double.isFinite(value) || value <= 0) return 0;
        long hundredths = hundredthsIfClose(value);
        double numerator = hundredths > 0 ? hundredths * 10_000.0 : Math.round(value * TIFF_DENOMINATOR);
        return (numerator + 0.25) / TIFF_DENOMINATOR;
    }
}
