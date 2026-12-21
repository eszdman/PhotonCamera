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

    @Test public void newestSevenWinDistanceTiesEvenAgainstHigherConfidence() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        var key = profile(2, false);
        for (int i = 1; i <= 10; i++) record(store, i, i * 1e-5, (11 - i) * 1e-8, 1 - .01f * i);
        DynamicNoiseStoreTest.awaitWrites();
        store = new DynamicNoiseStore(root);
        var estimate = store.getEstimate(key, 348);
        assertEquals(7e-5, estimate.s, 1e-15);
        assertEquals(4e-8, estimate.o, 1e-15);
        // Even a better fit keeps the original position in the chronological list.
        record(store, 1, 1e-6, 0, 1f);
        assertEquals(7e-5, store.getEstimate(key, 348).s, 1e-15);
        assertEquals(10, store.getBin(key, 348).count());
    }

    @Test public void lookupCrossesAnchoredRangesAndUsesScaledGeometricMidpoint() throws Exception {
        DynamicNoiseStore store = new DynamicNoiseStore(temporary.newFolder());
        var key = new DynamicNoiseStore.ProfileKey(2, 4096, 3072, false, 60);
        store.commitAndGet(key, 110, 1.1e-4, 1.21e-6, .01, 1f);
        var n = store.commitAndGet(key, 120, 4.8e-4, 12.96e-6, .01, .8f);
        assertEquals(1, store.getBin(key, 119).count());
        assertEquals(1, store.getBin(key, 120).count());
        assertEquals(2.4e-4, n.s, 1e-15);
        assertEquals(4.32e-6, n.o, 1e-15);
        store.commitAndGet(key, 41, 1e-4, 1e-6, .01, .9f);
        assertEquals(1, store.getBin(key, 119).count());
        assertEquals(2.4e-4, store.snapshot(key).get(120).s, 1e-15);
    }

    @Test public void robustComponentMediansUseDistanceBeforeRecency() throws Exception {
        DynamicNoiseStore store = new DynamicNoiseStore(temporary.newFolder());
        var key = profile(2, false);
        for (int i = 1; i <= 7; i++) record(store, i, i * 1e-5, (i % 7) * 1e-8, .81f);
        for (int i = 1; i <= 9; i++) store.commitAndGet(key, 350, 1, 1, .01 * i, 1f);
        var estimate = store.getEstimate(key, 348);
        assertEquals(4e-5, estimate.s, 1e-15);
        assertEquals(3e-8, estimate.o, 1e-15);
    }

    @Test public void localWindowThenSingleNearestThenAbstention() throws Exception {
        DynamicNoiseStore store = new DynamicNoiseStore(temporary.newFolder());
        var key = profile(2, false);
        store.commitAndGet(key, 168, 1.68e-4, 0, .01, .8f);
        store.commitAndGet(key, 169, 6.76e-4, 1e-5, .01, 1f);
        // ISO 168 is within 0.75 stop, 169 is outside.
        assertEquals(1e-4, store.getEstimate(key, 100).s, 1e-15);
        assertEquals(0, store.getEstimate(key, 101).o, 0);
        assertEquals(2.02e-4, store.getEstimate(key, 101).s, 1e-15);
        assertEquals(9e-5, store.getEstimate(key, 90).s, 1e-15);
        assertEquals(8.4e-5, store.getEstimate(key, 84).s, 1e-15);
        assertNull(store.getEstimate(key, 83));
        assertNull(store.getEstimate(key, 339));
    }

    @Test public void fullCapacityIsSharedAndRareRangesSurviveDaylightAndRestore() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        var key = profile(2, false);
        for (int i = 1; i <= 65; i++) record(store, i, 1e-4, 1e-6, .9f);
        assertEquals(64, store.getBin(key, 348).count());
        store.commitAndGet(key, 3200, .0032, .0001, .01, 1f);
        for (int i = 1; i <= 100; i++) store.commitAndGet(key, 100, 1e-4, 1e-6, i * .001, .9f);
        var profiles = store.exportProfiles();
        assertEquals(64, profiles.get(0).getAsJsonObject().getAsJsonArray("samples").size());
        DynamicNoiseStore restored = new DynamicNoiseStore(temporary.newFolder());
        restored.importProfiles(profiles);
        for (var test : new DynamicNoiseStore[]{store, new DynamicNoiseStore(root), restored}) {
            assertEquals(1, test.getBin(key, 3200).count());
            assertEquals(31, test.getBin(key, 348).count());
            assertEquals(32, test.getBin(key, 100).count());
            assertEquals(.0032, test.getEstimate(key, 3200).s, 0);
        }
    }

    @Test public void compactOversizedHistoryBeforeBackupAndOnFirstRead() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        var key = profile(2, false);
        // A legacy window could contain the same key more than once in the raw history.
        var samples = new com.google.gson.JsonArray();
        for (int i = 0; i < 90; i++) {
            var item = new com.google.gson.JsonObject();
            item.addProperty("key", i == 89 ? 0 : i);
            item.addProperty("iso", i == 0 || i == 89 ? 1600 : 100);
            item.addProperty("confidence", i == 0 ? .95 : .85);
            item.addProperty("s", i == 0 ? .0016 : .0001);
            item.addProperty("o", 0);
            samples.add(item);
        }
        var dto = new com.google.gson.JsonObject();
        dto.addProperty("version", 10);
        dto.addProperty("physicalID", 2);
        dto.addProperty("binned", false);
        dto.addProperty("rawWidth", 4096);
        dto.addProperty("rawHeight", 3072);
        dto.addProperty("minIso", 100);
        dto.add("samples", samples);
        File file = new File(root, key + ".json");
        try (var writer = new java.io.FileWriter(file)) {
            writer.write(dto.toString());
        }
        assertEquals(64, store.exportProfiles().get(0).getAsJsonObject().getAsJsonArray("samples").size());
        assertEquals(63, store.getBin(key, 100).count());
        assertEquals(.0016, store.getEstimate(key, 1600).s, 0);
        DynamicNoiseStoreTest.awaitWrites();
        com.google.gson.JsonArray retained;
        try (var reader = new java.io.FileReader(file)) {
            retained = com.google.gson.JsonParser.parseReader(reader).getAsJsonObject().getAsJsonArray("samples");
        }
        assertEquals(64, retained.size());
        assertEquals(26, retained.get(1).getAsJsonObject().get("key").getAsInt());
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
