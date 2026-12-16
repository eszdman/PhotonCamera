package com.particlesdevs.photoncamera.settings;

import androidx.annotation.Keep;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.settings.annotations.TunableAction;

import java.io.File;

/** Capture and settings must address the same device-local profile tree. */
@Keep
public final class HotPixelStore {
    private HotPixelStore() {}

    private static File root() {
        return new File(PhotonCamera.getAppContext().getNoBackupFilesDir(), "hot-pixels");
    }

    public static String profileDirectory(int physicalID, int width, int height) {
        return new File(root(), physicalID + "-" + width + "x" + height).getAbsolutePath();
    }

    /** Trusted [stored x, stored y, minimum shutter ns] triples, in raster order. */
    public static long[] snapshot(int physicalId, int sourceWidth, int sourceHeight,
            int width, int height, int cfa, int left, int top, boolean binned) {
        System.loadLibrary("ncnnMl");
        return snapshot(profileDirectory(physicalId, sourceWidth, sourceHeight),
                width, height, cfa, left, top, binned);
    }

    private static native long[] snapshot(String directory, int width, int height, int cfa,
            int left, int top, boolean binned);
    private static native long savedHotPixels(String root, boolean reset);

    public static String savedHotPixelSummary() {
        System.loadLibrary("ncnnMl");
        return "Saved hot pixels across all cameras and resolutions: " + savedHotPixels(root().getAbsolutePath(), false);
    }

    @TunableAction(title = "Reset adaptive hot-pixel map", category = "Merge",
            description = "Clear saved hot pixels for all cameras and resolutions",
            summaryMethod = "savedHotPixelSummary",
            confirmation = "Clear saved hot pixels for all cameras, resolutions and binning modes? This cannot be undone.",
            successMessage = "Adaptive hot-pixel maps reset",
            failureMessage = "Could not reset adaptive hot-pixel maps")
    public static void resetAdaptiveHotPixelMap() {
        System.loadLibrary("ncnnMl");
        savedHotPixels(root().getAbsolutePath(), true);
    }
}
