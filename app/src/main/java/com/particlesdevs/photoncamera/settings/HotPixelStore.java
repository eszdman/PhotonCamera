package com.particlesdevs.photoncamera.settings;

import android.util.Pair;
import androidx.annotation.Keep;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.annotations.TunableAction;

import java.io.File;
import java.nio.ByteBuffer;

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

    /** Unlimited averages the full sensor plane, with no software crop or binning. */
    public static void repairUnlimited(ByteBuffer output, Parameters p, long exposureNs) {
        if (exposureNs <= 0) return;
        double s = 0, o = 0;
        for (Pair<Double, Double> n : p.noiseModeler.computeModel) {
            s += n.first;
            o += n.second;
        }
        double[] tuning = TunableSettingsAdapter.mergePacket(
                PhotonCamera.getSettingsManagerStatic().getDefaultPreferences().getAll());
        repairStack(profileDirectory(p.physicalID, p.rawSize.x, p.rawSize.y), p.rawSize.x, p.rawSize.y,
                p.cfaPattern, exposureNs, s / 3, o / 3, tuning, output);
    }

    private static native void repairStack(String directory, int width, int height, int cfa,
            long exposureNs, double s, double o, double[] tuning, ByteBuffer output);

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
