package com.particlesdevs.photoncamera.processing;

import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.settings.TunableSettingsManager;

import java.util.Locale;

/** The plain-text parameter block shared by capture, RAW export and replay. */
public final class ProcessingDescription {
    public final boolean denoise;
    public final float sharpness, saturation, contrast, noiseStrength, mergeStrength, shadows;
    private final double exposureCompensation, compressor;
    private final int colorMethod, previewFormat;

    private ProcessingDescription(Settings settings, boolean denoise, float shadows) {
        this.denoise = denoise;
        sharpness = PreferenceKeys.getSharpnessValue();
        saturation = (float) PreferenceKeys.getSaturationValue();
        contrast = (float) PreferenceKeys.getContrastValue();
        noiseStrength = PreferenceKeys.getFloat(PreferenceKeys.Key.KEY_NOISESTR_SEEKBAR);
        mergeStrength = PhotonCamera.getSettingsManagerStatic().getDefaultPreferences()
                .getFloat(TunableSettingsManager.MERGE_STRENGTH_KEY, 0f);
        this.shadows = shadows;
        exposureCompensation = settings.exposureCompensation;
        compressor = settings.compressor;
        colorMethod = settings.colorMethod;
        previewFormat = settings.previewFormat;
    }

    public static ProcessingDescription forCapture() {
        Settings settings = PhotonCamera.getSettings();
        return new ProcessingDescription(settings, settings.hdrxNR, (float) settings.shadows);
    }

    public static ProcessingDescription forReplay() {
        return new ProcessingDescription(PhotonCamera.getSettings(), PreferenceKeys.isHdrxNrOn(),
                PreferenceKeys.getFloat(PreferenceKeys.Key.KEY_SHADOWS_SEEKBAR));
    }

    /** Source fields are omitted if the file doesn't identify them; never borrow them from the live camera. */
    public String format(Boolean hasGainMap, Integer frameCount, String cameraId, double focalLength,
                         String replaySource, String timings, Long peakMemoryMB) {
        StringBuilder text = new StringBuilder();
        if (replaySource != null) line(text, "ReplaySource", replaySource);
        if (hasGainMap != null) line(text, "hasGainMap", hasGainMap);
        if (frameCount != null) line(text, "FrameCount", frameCount);
        if (cameraId != null && !cameraId.isEmpty()) line(text, "CameraID", cameraId);
        line(text, "DenoiseOn", denoise);
        decimal(text, "Sharp", sharpness);
        decimal(text, "Sat", saturation);
        decimal(text, "Contrast", contrast);
        decimal(text, "ExpoCorrect", exposureCompensation);
        decimal(text, "Denoise", noiseStrength);
        decimal(text, "Noise Merging", mergeStrength);
        decimal(text, "Shadows", shadows);
        decimal(text, "Compressor", compressor);
        line(text, "Color", colorMethod);
        line(text, "PreviewFormat", previewFormat);
        if (Double.isFinite(focalLength)) decimal(text, "FocalL", focalLength);
        if (!timings.isEmpty()) {
            if (text.length() > 0) text.append('\n');
            text.append(timings);
        }
        if (peakMemoryMB != null) line(text, "PeakMemory", peakMemoryMB + "MB");
        line(text, "Version", PhotonCamera.getVersion());
        return text.toString();
    }

    public static String timingSummary(long totalNs, Long prepareRawNs, long mergeNs, long postNs) {
        return "TotalProcessingTime=" + totalNs / 1_000_000 + "ms"
                + (prepareRawNs == null ? "" : "\n PrepareRawTime=" + prepareRawNs / 1_000_000 + "ms")
                + "\n MergeTime=" + mergeNs / 1_000_000 + "ms\n " + postProcessingTime(postNs);
    }

    public static String postProcessingTime(long postNs) {
        return "PostProcessingTime=" + postNs / 1_000_000 + "ms";
    }

    private static void line(StringBuilder text, String key, Object value) {
        if (text.length() > 0) text.append('\n');
        text.append(key).append('=').append(value);
    }

    private static void decimal(StringBuilder text, String key, double value) {
        line(text, key, String.format(Locale.getDefault(), "%.2f", (float) value));
    }
}
