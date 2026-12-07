package com.particlesdevs.photoncamera.processing.postpipeline;

import com.particlesdevs.photoncamera.processing.encoder.NativeJpeg;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import androidx.annotation.Keep;

import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.ml.ImageNoiseEstimator;
import com.particlesdevs.photoncamera.processing.render.ColorCorrectionTransform;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunablePngPreference;
import com.particlesdevs.photoncamera.util.FileManager;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Map;

/** Android capture metadata for one synchronous C++ post render. */
@Keep
final class NativePost {
    static { System.loadLibrary("ncnnMl"); }

    String wallStages = "", gpuStages = "";
    long prepareAssetsNs;
    final int width, height, sensorMode, cfa, rotation, mapWidth, mapHeight;
    int fullWidth, fullHeight, kernelWidth, kernelHeight, hsvWidth, hsvHeight, sensorWidth, sensorHeight;
    final boolean denoise, mirror, wideAspect, hdr;
    final float noiseS, noiseO, kernelSigma, saturation, contrast, shadows, sharpness;
    float captureRadius, captureIntensity;
    final float[] whitePoint, gainMap, sensorMatrix, displayMatrix, blackLevel;
    float[] cube, hsv, aberration;
    final String[] preferences;
    final String cache = PhotonCamera.getAppContext().getCacheDir().getAbsolutePath();

    NativePost(PostPipeline pipeline, Parameters p, boolean wideAspect) {
        Settings settings = PhotonCamera.getSettings();
        this.wideAspect = wideAspect;
        width = p.rawSize.x;
        height = p.rawSize.y;
        rotation = p.cameraRotation;
        mirror = p.mirror;
        sensorMode = settings.cfaPattern;
        cfa = p.cfaPattern;
        denoise = settings.hdrxNR;
        hdr = settings.ultraHdr;
        double multiplier = Math.pow(2, settings.noiseRstr);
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
        ColorCorrectionTransform.CorrectionMode mode = p.CCT.correctionMode;
        displayMatrix = mode == ColorCorrectionTransform.CorrectionMode.MATRIXES
                ? p.CCT.combineMatrix(whitePoint) : p.CCT.matrix;
        if (mode == ColorCorrectionTransform.CorrectionMode.CUBE || mode == ColorCorrectionTransform.CorrectionMode.CUBES) {
            float[][] resolved = mode == ColorCorrectionTransform.CorrectionMode.CUBE
                    ? p.CCT.cubes[0].cube : p.CCT.cubes[0].Combine(p.CCT.cubes[1], whitePoint);
            cube = new float[27];
            for (int i = 0; i < 3; ++i) System.arraycopy(resolved[i], 0, cube, i * 9, 9);
        }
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

    private static Bitmap bitmap(int width, int height) {
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    }

    Bitmap[] run(ByteBuffer raw, ShortBuffer kernels, float gainScale, NativeJpeg jpeg) {
        long start = android.os.SystemClock.elapsedRealtimeNanos();
        Bitmap watermark = null, lut = null;
        try {
            if (PreferenceKeys.isShowWatermarkOn()) {
                File custom = new File(FileManager.sPHOTON_TUNING_DIR, "watermark.png");
                if (custom.exists()) watermark = BitmapFactory.decodeFile(custom.getAbsolutePath());
                else try (InputStream stream = PhotonCamera.getAssetLoader().getInputStream("watermark/photoncamera_watermark.png")) {
                    watermark = BitmapFactory.decodeStream(stream);
                }
            }
            File file = TunablePngPreference.getSelectedPngFile(PhotonCamera.getAppContext(), "pref_tunable_initial_postlut", null);
            if (file != null) lut = BitmapFactory.decodeFile(file.getAbsolutePath());
            // On Android the guide-noise network loads from the APK asset manager.
            if (kernels == null) ImageNoiseEstimator.ensureLoaded();
            prepareAssetsNs = android.os.SystemClock.elapsedRealtimeNanos() - start;
            return render(raw, kernels, watermark, lut, gainScale, jpeg);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read capture watermark", e);
        } finally {
            if (watermark != null) watermark.recycle();
            if (lut != null) lut.recycle();
        }
    }

    private native Bitmap[] render(ByteBuffer raw, ShortBuffer kernels, Bitmap watermark, Bitmap lut, float gainScale, NativeJpeg jpeg);
}
