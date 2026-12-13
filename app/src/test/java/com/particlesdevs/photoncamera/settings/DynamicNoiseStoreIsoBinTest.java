package com.particlesdevs.photoncamera.settings;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.*;

public class DynamicNoiseStoreIsoBinTest {
    private static DynamicNoiseStore.ProfileKey profile(int id, boolean binned) {
        return new DynamicNoiseStore.ProfileKey(id, 4096, 3072, binned);
    }

    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private static void record(DynamicNoiseStore store, int scene, double s, double o, float score) {
        store.commitAndGet(profile(2, false), 348, s, o, scene * .01, score);
    }

    @Test public void fullWindowCombinesFiveMostConfidentPairsInEitherDirection() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        for (int i = 1; i <= 5; i++) record(store, i, 1e-5, 1e-8, .81f);
        for (int i = 6; i <= 9; i++) record(store, i, 5e-5, 4e-7, .95f);
        record(store, 10, 8e-5, 2e-7, 1f);
        double expectedS = (4 * (double).95f * 5e-5 + 8e-5) / (4 * (double).95f + 1);
        double expectedO = (4 * (double).95f * 4e-7 + 2e-7) / (4 * (double).95f + 1);
        for (int pass = 0; pass < 2; pass++) {
            DynamicNoiseStore.NoiseEstimate result = store.getEstimate(profile(2, false), 348);
            assertEquals(expectedS, result.s, 1e-15);
            assertEquals(expectedO, result.o, 1e-15);
            if (pass == 0) {
                // Rebin and reload. Reshooting an existing exposure must keep its one vote.
                store.commitAndGet(profile(2, false), 50, 1e-5, 2e-7, .01, 1f);
                DynamicNoiseStoreTest.awaitWrites();
                store = new DynamicNoiseStore(root);
                record(store, 10, 1e-6, 1e-8, .9f);
                assertEquals(10, store.getBin(profile(2, false), 348).count());
            }
        }
        // Evict the eldest entry. A quieter, highly confident pair can also win.
        record(store, 11, 1e-6, 1e-8, 1f);
        assertEquals(10, store.getBin(profile(2, false), 348).count());
        assertTrue(store.getEstimate(profile(2, false), 348).s < expectedS);
    }

    @Test public void equalConfidenceIncludesEveryTiedPair() throws Exception {
        DynamicNoiseStore store = new DynamicNoiseStore(temporary.newFolder());
        for (int i = 1; i <= 5; i++) record(store, i, 1e-5, 1e-7, 1f);
        for (int i = 6; i <= 10; i++) record(store, i, 9e-5, 5e-7, 1f);
        DynamicNoiseStore.NoiseEstimate result = store.getEstimate(profile(2, false), 348);
        assertEquals(5e-5, result.s, 1e-15);
        assertEquals(3e-7, result.o, 1e-15);
    }

    @Test public void repeatExposureKeepsMostConfidentPair() throws Exception {
        DynamicNoiseStore store = new DynamicNoiseStore(temporary.newFolder());
        record(store, 1, 1e-5, 1e-8, .85f);
        record(store, 1, 6e-5, 4e-7, .95f);
        record(store, 1, 2e-5, 2e-7, .90f);
        assertEquals(1, store.getBin(profile(2, false), 348).count());
        DynamicNoiseStore.NoiseEstimate result = store.getEstimate(profile(2, false), 348);
        assertEquals(6e-5, result.s, 1e-15);
        assertEquals(4e-7, result.o, 1e-15);
    }

    @org.junit.After public void finishPersistence() throws Exception {
        DynamicNoiseStoreTest.awaitWrites();
    }
}
