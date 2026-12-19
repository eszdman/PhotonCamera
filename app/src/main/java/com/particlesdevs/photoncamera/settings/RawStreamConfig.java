package com.particlesdevs.photoncamera.settings;

import android.content.SharedPreferences;
import android.graphics.ImageFormat;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Size;

import com.particlesdevs.photoncamera.util.RawFormat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;

/** Per-physical-camera ImageReader format, independent of burst storage. */
public final class RawStreamConfig {
    static final String AUTO = "RAW_PACKED(AUTO)";
    private static final String SENSOR = "RAW_SENSOR";

    private RawStreamConfig() {}

    static String key(String physicalId) {
        return "pref_sensorconfig_" + physicalId + "_rawformat";
    }

    // Use stable names, not list indices: each sensor can advertise a different subset.
    static String[] choices(int[]... outputs) {
        SortedSet<Integer> depths = new TreeSet<>();
        for (int[] formats : outputs) {
            if (formats == null) continue;
            for (int format : formats) {
                int bits = RawFormat.packedBits(format);
                if (bits != 0) depths.add(bits);
            }
        }
        List<String> choices = new ArrayList<>();
        choices.add(AUTO);
        choices.add(SENSOR);
        for (int bits : depths) choices.add("RAW" + bits);
        return choices.toArray(new String[0]);
    }

    public static int select(SharedPreferences prefs, String physicalId, StreamConfigurationMap map,
                             VendorStreamConfigurations vendor, Size target, Integer whiteLevel) {
        String choice = prefs.getString(key(physicalId), AUTO);
        boolean automatic = AUTO.equals(choice);
        if (automatic) {
            if (whiteLevel == null || whiteLevel <= 0) return ImageFormat.RAW_SENSOR;
            choice = "RAW" + (Integer.SIZE - Integer.numberOfLeadingZeros(whiteLevel));
        }
        int format = switch (choice) {
            case "RAW10" -> ImageFormat.RAW10;
            case "RAW12" -> ImageFormat.RAW12;
            case "RAW14" -> RawFormat.RAW14;
            default -> ImageFormat.RAW_SENSOR;
        };
        if (format == ImageFormat.RAW_SENSOR) return format;
        if (supports(map, format, target)) return format;
        // Vendor outputs are opt-in, even if they match the sensor's white level.
        if (!automatic && vendor.supports(format, target)) return format;
        return ImageFormat.RAW_SENSOR;
    }

    private static boolean supports(StreamConfigurationMap map, int format, Size target) {
        if (map == null) return false;
        for (int output : map.getOutputFormats()) {
            if (output != format) continue;
            Size[] sizes = map.getOutputSizes(format);
            if (sizes != null && Arrays.asList(sizes).contains(target)) return true;
            sizes = map.getHighResolutionOutputSizes(format);
            return sizes != null && Arrays.asList(sizes).contains(target);
        }
        return false;
    }
}
