package com.particlesdevs.photoncamera.settings;

import org.junit.Rule;
import org.junit.Test;
import org.junit.After;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.lang.reflect.Field;
import java.io.FileWriter;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class DynamicNoiseStoreTest {
    private static DynamicNoiseStore.ProfileKey profile(int id, boolean binned) {
        return new DynamicNoiseStore.ProfileKey(id, 4096, 3072, binned);
    }

    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private DynamicNoiseStore newStore() throws Exception {
        return new DynamicNoiseStore(temporary.newFolder());
    }

    private static void addReferences(DynamicNoiseStore store, boolean binned) {
        // Known gain model, including a real ISO-independent read-noise floor.
        for (int iso : new int[]{400, 800, 1600}) {
            for (int scene = 1; scene <= 3; scene++) {
                double scale = binned ? 0.25 : 1;
                store.commitAndGet(profile(2, binned), iso, 8e-7 * iso * scale,
                        (2e-12 * iso * iso + 2e-7) * scale, scene * .01, 1f);
            }
        }
    }

    @Test public void backupIncludesPendingAndUnloadedProfilesAndRestoresBothModes() throws Exception {
        File root = temporary.newFolder();
        addReferences(new DynamicNoiseStore(root), false);
        DynamicNoiseStore source = new DynamicNoiseStore(root);
        addReferences(source, true);
        com.google.gson.JsonArray profiles = source.exportProfiles();
        assertEquals(2, profiles.size());

        DynamicNoiseStore target = newStore();
        assertNull(target.getEstimate(profile(2, false), 800));
        target.importProfiles(com.google.gson.JsonParser.parseString(profiles.toString()).getAsJsonArray());
        for (boolean binned : new boolean[]{false, true}) {
            DynamicNoiseStore.NoiseEstimate expected = source.getEstimate(profile(2, binned), 800);
            DynamicNoiseStore.NoiseEstimate restored = target.getEstimate(profile(2, binned), 800);
            assertEquals(expected.s, restored.s, 0);
            assertEquals(expected.o, restored.o, 0);
        }
    }

    @Test public void lowConfidenceCannotInsertRebinOrSharpen() throws Exception {
        DynamicNoiseStore store = newStore();
        for (float score : new float[]{0, .799f, Float.NaN, Float.POSITIVE_INFINITY, 1.01f}) {
            assertNull(store.commitAndGet(profile(2, false), 100, 1e-4, 1e-6, .01, score));
        }
        assertNotNull(store.commitAndGet(profile(2, false), 100, 1e-4, 1e-6, .01, .8f));
        assertEquals(1e-4, store.commitAndGet(profile(2, false), 100, 1e-5, 1e-7, .01, .79f).s, 1e-15);
        assertEquals(1, store.getBin(profile(2, false), 100).count());
        store.commitAndGet(profile(2, false), 25, 1e-5, 1e-7, .02, 0f);
        assertNull(store.getBin(profile(2, false), 25));
    }

    @Test public void normalizeToExactIsoWithinStopBucket() throws Exception {
        DynamicNoiseStore store = newStore();
        store.commitAndGet(profile(2, false), 100, 1e-4, 1e-6, .01, 1f);
        DynamicNoiseStore.NoiseEstimate model = store.getEstimate(profile(2, false), 140);
        assertEquals(1.4e-4, model.s, 1e-15);
        assertEquals(1.96e-6, model.o, 1e-15);
    }

    @Test public void higherIsoHistoryCannotCapDirectNetworkEstimates() throws Exception {
        DynamicNoiseStore store = newStore();
        store.commitAndGet(profile(2, false), 50, 6e-5, 4e-7, .01, .95f);
        addReferences(store, false);
        DynamicNoiseStore.NoiseEstimate model = store.getEstimate(profile(2, false), 50);
        assertEquals(6e-5, model.s, 1e-14);
        assertEquals(4e-7, model.o, 1e-14);
    }

    @Test public void emptyBinStaysEmptyWithMatureHighIsoHistory() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        addReferences(store, false);
        awaitWrites();
        DynamicNoiseStore reloaded = new DynamicNoiseStore(root);
        assertNotNull(reloaded.getEstimate(profile(2, false), 800));
        assertNull(reloaded.getEstimate(profile(2, false), 50));
        assertNull(reloaded.commitAndGet(profile(2, false), 50, 6e-5, 4e-7, .01, .79f));
        assertNull(reloaded.getBin(profile(2, false), 50));
        DynamicNoiseStore.NoiseEstimate first = reloaded.commitAndGet(profile(2, false), 50, 6e-5, 4e-7, .01, .95f);
        assertEquals(6e-5, first.s, 1e-15);
        assertEquals(4e-7, first.o, 1e-15);
    }

    @Test public void binnedAndFullResolutionHistoriesNeverMix() throws Exception {
        DynamicNoiseStore store = newStore();
        store.commitAndGet(profile(2, false), 100, 1e-4, 1e-6, .01, 1f);
        store.commitAndGet(profile(2, true), 100, 2.5e-5, 2.5e-7, .01, 1f);
        assertEquals(1e-4, store.getEstimate(profile(2, false), 100).s, 1e-15);
        assertEquals(2.5e-5, store.getEstimate(profile(2, true), 100).s, 1e-15);
        addReferences(store, true);
        assertNotNull(store.getEstimate(profile(2, true), 800));
        assertNull(store.getEstimate(profile(2, false), 800));
        // Exactly one stop away: each mode must fall back to its own closest sample.
        assertEquals(1.25e-5, store.getEstimate(profile(2, true), 50).s, 1e-15);
        assertEquals(5e-5, store.getEstimate(profile(2, false), 50).s, 1e-15);
    }

    @Test public void invalidMeasurementsDoNotPoisonHistory() throws Exception {
        DynamicNoiseStore store = newStore();
        assertNull(store.commitAndGet(profile(2, false), 0, 1e-4, 1e-6, .01, 1f));
        assertNull(store.commitAndGet(profile(2, false), 100, Double.NaN, 1e-6, .01, 1f));
        store.commitAndGet(profile(2, false), 100, 1e-4, 1e-6, .01, 1f);
        assertEquals(1e-4, store.commitAndGet(profile(2, false), 100, 1, Double.POSITIVE_INFINITY, .02, 1f).s, 1e-15);
        assertEquals(1, store.getBin(profile(2, false), 100).count());
    }

    @Test public void rebinningDoesNotChangeExactIsoModel() throws Exception {
        DynamicNoiseStore store = newStore();
        store.commitAndGet(profile(2, false), 200, 2e-4, 4e-6, .01, 1f);
        store.commitAndGet(profile(2, false), 50, 5e-5, 2.5e-7, .02, 1f);
        assertEquals(2e-4, store.getEstimate(profile(2, false), 200).s, 1e-15);
        assertEquals(4e-6, store.getEstimate(profile(2, false), 200).o, 1e-15);
    }

    @Test public void persistenceRetainsSamplingModeAndModels() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        store.commitAndGet(profile(2, false), 100, 1e-4, 1e-6, .01, 1f);
        store.commitAndGet(profile(2, true), 100, 2.5e-5, 2.5e-7, .01, 1f);
        awaitWrites();
        assertTrue(new File(root, "2_4096x3072.json").isFile());
        assertTrue(new File(root, "2_4096x3072_binned.json").isFile());
        DynamicNoiseStore reloaded = new DynamicNoiseStore(root);
        assertEquals(1e-4, reloaded.getEstimate(profile(2, false), 100).s, 1e-15);
        assertEquals(2.5e-5, reloaded.getEstimate(profile(2, true), 100).s, 1e-15);
    }

    @Test public void legacyProfilesAreClaimedOnlyOnceAndSurviveBackup() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        for (boolean binned : new boolean[]{false, true}) {
            File old = new File(root, binned ? "2_binned.json" : "2.json");
            try (FileWriter writer = new FileWriter(old)) {
                writer.write("{\"version\":8,\"physicalID\":2,\"binned\":" + binned
                        + ",\"minIso\":100,\"samples\":[{\"iso\":100,\"s\":0.0001,\"o\":0.000001,"
                        + "\"key\":123,\"confidence\":0.95}]}");
            }
        }
        DynamicNoiseStore restored = newStore();
        restored.importProfiles(store.exportProfiles()); // Before first use on the original device.
        for (boolean binned : new boolean[]{false, true}) {
            DynamicNoiseStore.ProfileKey small = profile(2, binned);
            DynamicNoiseStore.ProfileKey large = new DynamicNoiseStore.ProfileKey(2, 8192, 6144, binned);
            assertEquals(1e-4, restored.getEstimate(large, 100).s, 1e-15);
            assertNull(restored.getEstimate(small, 100));
            assertEquals(1e-4, store.getEstimate(small, 100).s, 1e-15);
            assertFalse(new File(root, binned ? "2_binned.json" : "2.json").exists());
            assertNull(store.getEstimate(large, 100));
            store.commitAndGet(large, 100, 3e-4, 2e-6, .01, 1f);
        }
        com.google.gson.JsonArray profiles = store.exportProfiles();
        assertEquals(4, profiles.size());
        for (com.google.gson.JsonElement entry : profiles) {
            assertEquals(9, entry.getAsJsonObject().get("version").getAsInt());
        }
        restored.importProfiles(profiles);
        for (boolean binned : new boolean[]{false, true}) {
            assertEquals(1e-4, restored.getEstimate(profile(2, binned), 100).s, 1e-15);
            assertEquals(3e-4, restored.getEstimate(new DynamicNoiseStore.ProfileKey(2, 8192, 6144, binned), 100).s, 1e-15);
        }
    }

    @Test public void unscoredHistoryIsDiscardedBeforeAcceptingNetworkSamples() throws Exception {
        for (int version : new int[]{6, 7}) verifyDiscardedVersion(version);
    }

    private void verifyDiscardedVersion(int version) throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        for (boolean binned : new boolean[]{false, true}) {
            File file = new File(root, binned ? "2_binned.json" : "2.json");
            try (FileWriter writer = new FileWriter(file)) {
                writer.write("{\"version\":" + version + ",\"physicalID\":2,\"binned\":" + binned
                        + ",\"minIso\":100,\"samples\":[{\"iso\":100,\"s\":0.01,\"o\":0.001,\"key\":123}]}");
            }
            assertNull(store.commitAndGet(profile(2, binned), 100, 1e-4, 1e-6, .01, 0f));
            assertFalse(file.exists());
            store.commitAndGet(profile(2, binned), 100, 1e-4, 1e-6, .01, .8f);
            awaitWrites();
            try (java.io.FileReader reader = new java.io.FileReader(new File(root, profile(2, binned) + ".json"))) {
                com.google.gson.JsonObject saved = com.google.gson.JsonParser.parseReader(reader).getAsJsonObject();
                assertEquals(9, saved.get("version").getAsInt());
                assertEquals(.8f, saved.getAsJsonArray("samples").get(0).getAsJsonObject()
                        .get("confidence").getAsFloat(), 0f);
                assertEquals(1, saved.getAsJsonArray("samples").size());
            }
            DynamicNoiseStore.NoiseEstimate model = new DynamicNoiseStore(root).getEstimate(profile(2, binned), 100);
            assertEquals(1e-4, model.s, 1e-15);
            assertEquals(1e-6, model.o, 1e-15);
        }
    }

    @Test public void oldUnmarkedSamplingModesAreNotReused() throws Exception {
        File root = temporary.newFolder();
        try (FileWriter writer = new FileWriter(new File(root, "2.json"))) {
            writer.write("{\"version\":5,\"physicalID\":2,\"minIso\":50,\"samples\":["
                    + "{\"iso\":50,\"s\":1e-10,\"o\":6e-5,\"key\":123}]}");
        }
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        assertNull(store.getEstimate(profile(2, false), 50));
        assertNull(store.getEstimate(profile(2, true), 50));
    }

    @Test public void resetClearsQueuedSavesAllModesAndCooldown() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        for (int scene = 1; scene <= 20; scene++) {
            store.commitAndGet(profile(2, false), 100, 1e-4, 1e-6, scene * .01, 1f);
            store.commitAndGet(profile(2, true), 100, 2.5e-5, 2.5e-7, scene * .01, 1f);
            store.commitAndGet(profile(3, false), 200, 2e-4, 4e-6, scene * .01, 1f);
        }
        File backup = new File(root, "manual-backup.json");
        try (FileWriter writer = new FileWriter(backup)) { writer.write("keep"); }
        File pending = new File(root, "4_binned.json.tmp");
        try (FileWriter writer = new FileWriter(pending)) { writer.write("stale"); }
        store.resetAll();
        awaitWrites();
        assertNull(store.getEstimate(profile(2, false), 100));
        assertNull(store.getEstimate(profile(2, true), 100));
        assertNull(store.getEstimate(profile(3, false), 200));
        assertFalse(pending.exists());
        assertEquals(1, root.listFiles().length);
        assertTrue(backup.exists());
        DynamicNoiseStore reloaded = new DynamicNoiseStore(root);
        assertNull(reloaded.getEstimate(profile(2, false), 100));
        assertNull(reloaded.getEstimate(profile(2, true), 100));
        // The most recent scene must be eligible again after resetting.
        assertNotNull(store.commitAndGet(profile(2, false), 100, 8e-5, 8e-7, .20, 1f));
        assertEquals(1, store.getBin(profile(2, false), 100).count());
        assertEquals(8e-5, store.getEstimate(profile(2, false), 100).s, 1e-15);
    }

    @Test public void resetAllowsSameProcessToLoadRestoredModel() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        store.commitAndGet(profile(2, false), 100, 1e-4, 1e-6, .01, 1f);
        awaitWrites();
        File model = new File(root, "2_4096x3072.json");
        byte[] backup = java.nio.file.Files.readAllBytes(model.toPath());
        store.resetAll();
        java.nio.file.Files.write(model.toPath(), backup);
        assertEquals(1e-4, store.getEstimate(profile(2, false), 100).s, 1e-15);
    }

    static void awaitWrites() throws Exception {
        Field field = DynamicNoiseStore.class.getDeclaredField("ioExecutor");
        field.setAccessible(true);
        ((ExecutorService) field.get(null)).submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    @After public void finishPersistence() throws Exception {
        awaitWrites();
    }
}
