package com.particlesdevs.photoncamera.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Point;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.params.LensShadingMap;

import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.render.ColorCorrectionTransform;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.SettingsManager;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CrawPreviewSettingsTest {
    @Test public void stillKeepsTheMeteringNeutralWithoutApplyingWhiteBalanceTwice() {
        Parameters p = mock(Parameters.class);
        p.mapSize = mock(Point.class);
        p.mapSize.x = 2;
        p.mapSize.y = 1;
        p.gainMap = new float[]{2,1,1,2, 3,2,2,3};
        p.cameraRotation = 90;
        p.whiteLevel = 4095;
        p.blackLevel = new float[]{64, 65, 66, 67};
        p.whitePoint = new float[]{.5f, 1, .25f};
        p.sensorToProPhoto = new float[]{2,0,0, 0,1,0, 0,0,4};
        p.CCT = new ColorCorrectionTransform();
        p.CCT.matrix = new float[]{1,0,0, 0,1,0, 0,0,1};
        CrawWriter.Preview preview = CrawMetadata.stillPreview(null, p);
        p.whitePoint[0] = 1;
        p.gainMap[0] = 1;
        assertEquals(2, preview.shadingColumns);
        assertEquals(1, preview.shadingRows);
        assertArrayEquals(new float[]{2,1,1,2, 3,2,2,3}, preview.shading, 0);
        assertArrayEquals(new double[]{90,4095, 64,65,66,67, .5,1,.25, 2,0,0, 0,1,0, 0,0,4, 2},
                preview.calibration, 0);
    }

    @Test public void videoUsesStoredCropWithoutStretchingTheFullMap() {
        CrawMetadata geometry = new CrawMetadata();
        geometry.setGeometry(mock(CameraCharacteristics.class), 12, 10, 2, 6);
        LensShadingMap map = mock(LensShadingMap.class);
        when(map.getColumnCount()).thenReturn(1);
        when(map.getRowCount()).thenReturn(2);
        doAnswer(call -> {
            float[] values = {1,2,3,4, 10,11,12,13};
            System.arraycopy(values, 0, call.getArgument(0), 0, values.length);
            return null;
        }).when(map).copyGainFactors(org.mockito.ArgumentMatchers.any(float[].class), org.mockito.ArgumentMatchers.eq(0));
        CrawWriter.Preview preview = new CrawWriter.Preview(90, 1023, null, null, null);
        geometry.attachVideoShading(preview, map);
        assertArrayEquals(new float[]{3,4,5,6, 8,9,10,11}, preview.shading, 1e-5f);
    }

    @Test public void missingUnityAndMalformedMapsKeepUncorrectedPreview() {
        CrawWriter.Preview preview = new CrawWriter.Preview(0, 1023, null, null, null);
        preview.withShading(null, 1, 1);
        preview.withShading(new float[]{1,1,1,1}, 1, 1);
        preview.withShading(new float[]{2,1,1,Float.NaN}, 1, 1);
        preview.withShading(new float[]{2,1,1,1}, 2, 2);
        assertNull(preview.shading);
    }

    @Test public void sensorAndCameraCcmModesWorkWithoutAnApplication() {
        CrawWriter.Preview sensor = new CrawWriter.Preview(0, 1023, null, null, null);
        assertEquals(0, sensor.calibration[18], 0);
        assertNull(sensor.tunables);
        assertNull(sensor.tone);
        CrawWriter.Preview ccm = CrawWriter.Preview.linearSrgb(0, 1023, null,
                new float[]{.5f, 1, .25f}, new float[]{1,0,0, 0,1,0, 0,0,1});
        assertEquals(1, ccm.calibration[18], 0);
        assertEquals(.5, ccm.calibration[6], 0);
    }

    @Test public void unreadablePreferencesDoNotPreventRecording() {
        Context context = mock(Context.class);
        SettingsManager manager = mock(SettingsManager.class);
        when(manager.getDefaultPreferences()).thenThrow(new IllegalStateException("Unavailable"));
        try (var camera = mockStatic(PhotonCamera.class)) {
            camera.when(PhotonCamera::getAppContext).thenReturn(context);
            camera.when(PhotonCamera::getSettingsManagerStatic).thenReturn(manager);
            CrawWriter.Preview preview = new CrawWriter.Preview(90, 1023, null, null, null);
            assertNull(preview.tunables);
            assertNull(preview.tone);
            assertEquals(90, preview.calibration[0], 0);
        }
    }

    @Test public void previewKeepsToneButNeverIncludesTheCreativeLook() {
        Context context = mock(Context.class);
        SettingsManager manager = mock(SettingsManager.class);
        SharedPreferences prefs = mock(SharedPreferences.class);
        when(manager.getDefaultPreferences()).thenReturn(prefs);
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("other_key", true);
        values.put("pref_tunable_initial_postlut", "Look.png");
        values.put("pref_tunable_autoexposurecurve_histsize", 512);
        doReturn(values).when(prefs).getAll();
        Settings settings = new Settings();
        settings.saturation = 1.25;
        settings.contrastMpy = -.25;
        settings.shadows = .5;
        try (var camera = mockStatic(PhotonCamera.class)) {
            camera.when(PhotonCamera::getAppContext).thenReturn(context);
            camera.when(PhotonCamera::getSettingsManagerStatic).thenReturn(manager);
            camera.when(PhotonCamera::getSettings).thenReturn(settings);
            CrawWriter.Preview preview = CrawWriter.Preview.linearSrgb(0, 1023, null, null, null);
            verify(prefs).getAll();
            assertEquals("Look.png", values.get("pref_tunable_initial_postlut"));
            values.remove("pref_tunable_autoexposurecurve_histsize");
            settings.saturation = 1;
            settings.contrastMpy = settings.shadows = 0;
            assertArrayEquals(new String[]{"pref_tunable_autoexposurecurve_histsize", "512"}, preview.tunables);
            assertArrayEquals(new float[]{1.25f, -.25f, .5f, 0}, preview.tone, 0);

            CrawWriter.Preview defaults = new CrawWriter.Preview(0, 1023, null, null, null);
            assertNull(defaults.tunables);
            assertNull(defaults.tone);
        }
    }
}
