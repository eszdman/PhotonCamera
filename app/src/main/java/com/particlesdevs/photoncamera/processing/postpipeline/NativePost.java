package com.particlesdevs.photoncamera.processing.postpipeline;

import androidx.annotation.Keep;

import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.ProcessingDescription;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.processing.ml.ImageNoiseEstimator;
import com.particlesdevs.photoncamera.processing.render.Converter;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.settings.TunableSettingsAdapter;
import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunablePngPreference;
import com.particlesdevs.photoncamera.util.FileManager;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;

/** Android capture metadata for one synchronous C++ post render. */
@Keep
final class NativePost {
    static { System.loadLibrary("ncnnMl"); }

    String wallStages = "", gpuStages = "";
    long postProcessingNs; // Post graph setup, render and readback only.
    final int width, height, sensorMode, cfa, rotation, mapWidth, mapHeight;
    int fullWidth, fullHeight, kernelWidth, kernelHeight, hsvWidth, hsvHeight, sensorWidth, sensorHeight;
    final boolean denoise, mirror, wideAspect, hdr, displayP3, tenBit;
    final float noiseS, noiseO, noiseMultiplier, kernelSigma, saturation, contrast, shadows, sharpness;
    float captureRadius, captureIntensity;
    final float[] whitePoint, gainMap, sensorMatrix, displayMatrix, blackLevel;
    float[] hsv, aberration;
    final String[] preferences;
    final double[] replayMergeSettings;
    final ProcessingDescription replayDescription;
    final String cache = PhotonCamera.getAppContext().getCacheDir().getAbsolutePath();

    NativePost(PostPipeline pipeline, Parameters p, boolean wideAspect) {
        Settings settings = PhotonCamera.getSettings();
        replayDescription = null;
        replayMergeSettings = null;
        this.wideAspect = wideAspect;
        width = p.rawSize.x;
        height = p.rawSize.y;
        mirror = p.mirror;
        rotation = PostPipeline.renderRotation(p.cameraRotation, mirror);
        sensorMode = settings.cfaPattern;
        cfa = p.cfaPattern;
        denoise = settings.hdrxNR;
        hdr = settings.ultraHdr;
        double multiplier = Math.pow(2, settings.noiseRstr);
        noiseMultiplier = (float) multiplier; // Native burst estimates bypass the merged model below.
        float slope = 0, offset = 0;
        for (int i = 0; i < 3; i++) {
            slope += p.noiseModeler.computeModel[i].first.floatValue();
            offset += p.noiseModeler.computeModel[i].second.floatValue();
        }
        noiseS = Math.max((float) ((slope / 3f) * multiplier), Float.MIN_NORMAL);
        noiseO = Math.max((float) ((offset / 3f) * multiplier), Float.MIN_NORMAL);
        kernelSigma = pipeline.kernelSigma;
        if (pipeline.kernelParamsSize != null) {
            kernelWidth = pipeline.kernelParamsSize.x;
            kernelHeight = pipeline.kernelParamsSize.y;
        }
        if (p.isCropped && p.fullRawSize != null) {
            fullWidth = p.fullRawSize.x;
            fullHeight = p.fullRawSize.y;
        }
        whitePoint = p.whitePoint;
        blackLevel = p.blackLevel.clone();
        for (int i = 0; i < blackLevel.length; i++)
            blackLevel[i] = blackLevel[i] / p.whiteLevel / p.whiteLevel;
        gainMap = p.gainMap;
        mapWidth = p.mapSize.x;
        mapHeight = p.mapSize.y;
        sensorMatrix = p.sensorToProPhoto;
        displayP3 = settings.isDisplayP3();
        tenBit = settings.isHeic10Bit()
                && com.particlesdevs.photoncamera.processing.encoder.HeicSupport
                        .isHeic10BitSupported();
        displayMatrix = displayP3
                ? Converter.toDisplayP3(p.CCT.matrixFor(whitePoint))
                : p.CCT.matrixFor(whitePoint);
        hsv = p.HSVMap;
        if (hsv != null) {
            hsvWidth = p.HSVMapSize[1];
            hsvHeight = p.HSVMapSize[0];
        }
        if (p.sensorPix != null) {
            sensorWidth = p.sensorPix.width();
            sensorHeight = p.sensorPix.height();
        }
        saturation = sensorMode == 4 ? 0f : (float) settings.saturation;
        contrast = (float) settings.contrastMpy;
        shadows = (float) settings.shadows;
        sharpness = PreferenceKeys.getSharpnessValue();
        if (p.sensorSpecifics != null) {
            captureRadius = p.sensorSpecifics.captureSharpeningS;
            captureIntensity = p.sensorSpecifics.captureSharpeningIntense;
            float[] correction = p.sensorSpecifics.aberrationCorrection;
            if (correction != null && correction.length >= 2 && (correction[0] != 0 || correction[1] != 0))
                aberration = correction;
        }
        ArrayList<String> prefs = new ArrayList<>();
        for (Map.Entry<String, ?> entry : PhotonCamera.getSettingsManagerStatic().getDefaultPreferences().getAll().entrySet()) {
            if (entry.getKey().startsWith("pref_tunable_")) {
                prefs.add(entry.getKey());
                prefs.add(String.valueOf(entry.getValue()));
            }
        }
        preferences = prefs.toArray(new String[0]);
    }

    // Camera-independent snapshot: all sensor metadata is supplied by the DNG.
    NativePost() {
        width = height = rotation = cfa = 0;
        sensorMode = 0; // A live camera's CFA override must not reinterpret another sensor's DNG.
        mapWidth = mapHeight = 1;
        mirror = false;
        wideAspect = PreferenceKeys.getBool(PreferenceKeys.Key.KEY_WIDE169);
        replayDescription = ProcessingDescription.forReplay();
        denoise = replayDescription.denoise;
        hdr = PreferenceKeys.isUltraHdrOn();
        displayP3 = PreferenceKeys.isDisplayP3On();
        tenBit = PreferenceKeys.isHeic10Bit()
                && com.particlesdevs.photoncamera.processing.encoder.HeicSupport
                        .isHeic10BitSupported();
        noiseS = noiseO = kernelSigma = 0;
        noiseMultiplier = (float) Math.pow(2, replayDescription.noiseStrength);
        saturation = replayDescription.saturation;
        contrast = replayDescription.contrast;
        shadows = replayDescription.shadows;
        sharpness = replayDescription.sharpness;
        whitePoint = new float[]{1, 1, 1};
        blackLevel = new float[4];
        gainMap = new float[]{1, 1, 1, 1};
        sensorMatrix = new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        // Replay gets its intermediate-to-sRGB matrix from the file, not the live camera.
        displayMatrix = displayP3 ? Converter.sRGBtoDisplayP3.clone() : sensorMatrix.clone();
        // Merge and post use the same current preferences, independent of the input file.
        Map<String, ?> current = PhotonCamera.getSettingsManagerStatic().getDefaultPreferences().getAll();
        replayMergeSettings = TunableSettingsAdapter.mergePacket(current);
        ArrayList<String> prefs = new ArrayList<>();
        for (Map.Entry<String, ?> entry : current.entrySet()) {
            if (entry.getKey().startsWith("pref_tunable_")) {
                prefs.add(entry.getKey());
                prefs.add(String.valueOf(entry.getValue()));
            }
        }
        preferences = prefs.toArray(new String[0]);
    }

    void runDng(File input, NativeFrame frame) throws java.io.IOException {
        runFile(pathBytes(input), null, frame);
    }

    void runArchive(BurstReprocessor archive, NativeFrame frame) throws java.io.IOException {
        runFile(null, archive, frame);
    }

    private void runFile(byte[] path, BurstReprocessor archive, NativeFrame frame) throws java.io.IOException {
        PhotonCamera.awaitVulkanPipelines();
        File watermark = new File(FileManager.sPHOTON_TUNING_DIR, "watermark.png");
        File lut = TunablePngPreference.getSelectedPngFile(PhotonCamera.getAppContext(), "pref_tunable_initial_postlut", null);
        ImageNoiseEstimator.ensureLoaded();
        renderFile(path, archive, PhotonCamera.getAppContext().getAssets(),
                PreferenceKeys.isShowWatermarkOn() ? (watermark.exists() ? pathBytes(watermark) : new byte[0]) : null,
                lut == null ? null : pathBytes(lut), frame);
        if (frame == null) return; // Merge-only archive replay already wrote its DNG metadata.
        // Standalone DNG replay records only the render. Burst replay also carries its existing merge metadata.
        String description = archive == null
                ? replayDescription.format(null, null, null, Double.NaN, "DNG",
                        ProcessingDescription.postProcessingTime(postProcessingNs), null)
                : archive.describe(archive.timingSummary(postProcessingNs));
        String stages = (archive == null ? "" : archive.timingStages()) + "\n VulkanPostWallMs=" + wallStages;
        if (!gpuStages.isEmpty()) stages += "\n VulkanPostGpuMs=" + gpuStages;
        frame.setReplayProcessing(description, stages);
    }

    private native void renderFile(byte[] input, BurstReprocessor archive, android.content.res.AssetManager assets,
                                  byte[] watermark, byte[] lut, NativeFrame frame) throws java.io.IOException;

    void run(ByteBuffer raw, ShortBuffer kernels, NativeFrame frame) {
        File watermark = new File(FileManager.sPHOTON_TUNING_DIR, "watermark.png");
        File lut = TunablePngPreference.getSelectedPngFile(PhotonCamera.getAppContext(), "pref_tunable_initial_postlut", null);
        if (kernels == null) ImageNoiseEstimator.ensureLoaded();
        render(raw, kernels, PhotonCamera.getAppContext().getAssets(),
                PreferenceKeys.isShowWatermarkOn() ? (watermark.exists() ? pathBytes(watermark) : new byte[0]) : null,
                lut == null ? null : pathBytes(lut), frame);
    }

    private static byte[] pathBytes(File file) {
        return file.getAbsolutePath().getBytes(StandardCharsets.UTF_8);
    }

    private native void render(ByteBuffer raw, ShortBuffer kernels, android.content.res.AssetManager assets,
                               byte[] watermark, byte[] lut, NativeFrame frame);
}
