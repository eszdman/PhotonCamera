package com.particlesdevs.photoncamera.processing.render;

import android.util.Pair;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertEquals;

@RunWith(AndroidJUnit4.class)
public class NoiseModelerBinningTest {
    @Test
    public void binnedProfile_scalesPerChannelBeforeStacking() {
        Pair<Double, Double>[] profile = new Pair[] {
                new Pair<>(0.004, 0.000008),
                new Pair<>(0.006, 0.000012),
                new Pair<>(0.008, 0.000016),
                new Pair<>(0.012, 0.000024)};
        NoiseModeler full = new NoiseModeler(profile, 1600, 100, 0, null);
        NoiseModeler binned = new NoiseModeler(profile, 1600, 100, 0, null, true);
        full.computeStackingNoiseModel(8);
        binned.computeStackingNoiseModel(8);
        for (int c = 0; c < 3; c++) {
            assertEquals(full.baseModel[c].first / 4.0, binned.baseModel[c].first, 1e-15);
            assertEquals(full.baseModel[c].second / 4.0, binned.baseModel[c].second, 1e-15);
            assertEquals(full.computeModel[c].first / 4.0, binned.computeModel[c].first, 1e-15);
            assertEquals(full.computeModel[c].second / 4.0, binned.computeModel[c].second, 1e-15);
        }
        assertEquals(0.004, profile[0].first, 1e-15);
        assertEquals(0.000008, profile[0].second, 1e-15);
    }

    @Test
    public void negativeCalibrationOffset_isClampedAfterEvaluation() {
        SpecificSettingSensor sensor = new SpecificSettingSensor();
        sensor.ModelerExists = true;
        java.util.Arrays.fill(sensor.NoiseModelerArr[0], 1e-6);
        java.util.Arrays.fill(sensor.NoiseModelerArr[2], -4.782e-12);
        java.util.Arrays.fill(sensor.NoiseModelerArr[3], 4.686e-7);
        for (int iso : new int[]{100, 400, 800}) {
            NoiseModeler model = new NoiseModeler(null, 800, iso, 0, sensor);
            model.computeStackingNoiseModel(10);
            double offset = Math.max(1e-10, 4.686e-7 - 4.782e-12 * iso * iso);
            assertEquals(iso * 1e-6, model.baseModel[0].first, 1e-15);
            assertEquals(offset, model.baseModel[0].second, 1e-15);
            assertEquals(Math.max(1e-10, offset / 10), model.computeModel[0].second, 1e-15);
        }
    }

    @Test
    public void uncalibratedSensor_usesMetadataOrGenericFallback() {
        SpecificSettingSensor sensor = new SpecificSettingSensor();
        Pair<Double, Double>[] profile = new Pair[]{new Pair<>(-0.001, 0.000008)};
        NoiseModeler model = new NoiseModeler(profile, 800, 400, 0, sensor);
        assertEquals(1e-10, model.baseModel[0].first, 0.0);
        assertEquals(0.000008, model.baseModel[0].second, 0.0);
        NoiseModeler generic = new NoiseModeler(null, 800, 400, 0, null);
        NoiseModeler fallback = new NoiseModeler(null, 800, 400, 0, sensor);
        assertEquals(generic.baseModel[0], fallback.baseModel[0]);
    }

    @Test
    public void binnedFallback_scalesGeneratedModelAndAnalyticFloors() {
        NoiseModeler full = new NoiseModeler(null, 1600, 100, 0, null);
        NoiseModeler binned = new NoiseModeler(null, 1600, 100, 0, null, true);
        assertEquals(full.baseModel[0].first / 4.0, binned.baseModel[0].first, 1e-15);
        assertEquals(full.baseModel[0].second / 4.0, binned.baseModel[0].second, 1e-15);
        assertEquals(full.SPlace(100) / 4.0, binned.SPlace(100), 1e-15);
        assertEquals(full.OPlace(100) / 4.0, binned.OPlace(100), 1e-15);
    }
}
