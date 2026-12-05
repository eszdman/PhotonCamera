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
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private DynamicNoiseStore newStore() throws Exception {
        return new DynamicNoiseStore(temporary.newFolder());
    }

    private static void addReferences(DynamicNoiseStore store, boolean binned) {
        // Known gain model, including a real ISO-independent read-noise floor.
        for (int iso : new int[]{400, 800, 1600}) {
            for (int scene = 1; scene <= 3; scene++) {
                double scale = binned ? 0.25 : 1;
                store.commitAndGet(2, iso, 8e-7 * iso * scale,
                        (2e-12 * iso * iso + 2e-7) * scale, scene * .01, binned, 1f);
            }
        }
    }

    @Test public void lowConfidenceCannotInsertRebinOrSharpen() throws Exception {
        DynamicNoiseStore store = newStore();
        for (float score : new float[]{0, .799f, Float.NaN, Float.POSITIVE_INFINITY, 1.01f}) {
            assertNull(store.commitAndGet(2, 100, 1e-4, 1e-6, .01, false, score));
        }
        assertNotNull(store.commitAndGet(2, 100, 1e-4, 1e-6, .01, false, .8f));
        assertEquals(1e-4, store.commitAndGet(2, 100, 1e-5, 1e-7, .01, false, .79f).s, 1e-15);
        assertEquals(1, store.getBin(2, 100).count());
        store.commitAndGet(2, 25, 1e-5, 1e-7, .02, false, 0f);
        assertNull(store.getBin(2, 25));
    }

    @Test public void normalizeToExactIsoWithinStopBucket() throws Exception {
        DynamicNoiseStore store = newStore();
        store.commitAndGet(2, 100, 1e-4, 1e-6, .01, false, 1f);
        DynamicNoiseStore.NoiseEstimate model = store.getEstimate(2, 140, false);
        assertEquals(1.4e-4, model.s, 1e-15);
        assertEquals(1.96e-6, model.o, 1e-15);
    }

    @Test public void higherIsoHistoryCannotCapDirectNetworkEstimates() throws Exception {
        DynamicNoiseStore store = newStore();
        store.commitAndGet(2, 50, 6e-5, 4e-7, .01, false, .95f);
        addReferences(store, false);
        DynamicNoiseStore.NoiseEstimate model = store.getEstimate(2, 50, false);
        assertEquals(6e-5, model.s, 1e-14);
        assertEquals(4e-7, model.o, 1e-14);
    }

    @Test public void emptyBinStaysEmptyWithMatureHighIsoHistory() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        addReferences(store, false);
        awaitWrites();
        DynamicNoiseStore reloaded = new DynamicNoiseStore(root);
        assertNotNull(reloaded.getEstimate(2, 800, false));
        assertNull(reloaded.getEstimate(2, 50, false));
        assertNull(reloaded.commitAndGet(2, 50, 6e-5, 4e-7, .01, false, .79f));
        assertNull(reloaded.getBin(2, 50));
        DynamicNoiseStore.NoiseEstimate first = reloaded.commitAndGet(2, 50, 6e-5, 4e-7, .01, false, .95f);
        assertEquals(6e-5, first.s, 1e-15);
        assertEquals(4e-7, first.o, 1e-15);
    }

    @Test public void binnedAndFullResolutionHistoriesNeverMix() throws Exception {
        DynamicNoiseStore store = newStore();
        store.commitAndGet(2, 100, 1e-4, 1e-6, .01, false, 1f);
        store.commitAndGet(2, 100, 2.5e-5, 2.5e-7, .01, true, 1f);
        assertEquals(1e-4, store.getEstimate(2, 100, false).s, 1e-15);
        assertEquals(2.5e-5, store.getEstimate(2, 100, true).s, 1e-15);
        addReferences(store, true);
        assertNotNull(store.getEstimate(2, 800, true));
        assertNull(store.getEstimate(2, 800, false));
        assertNull(store.getEstimate(2, 50, true));
        assertNull(store.getEstimate(2, 50, false));
    }

    @Test public void invalidMeasurementsDoNotPoisonHistory() throws Exception {
        DynamicNoiseStore store = newStore();
        assertNull(store.commitAndGet(2, 0, 1e-4, 1e-6, .01, false, 1f));
        assertNull(store.commitAndGet(2, 100, Double.NaN, 1e-6, .01, false, 1f));
        store.commitAndGet(2, 100, 1e-4, 1e-6, .01, false, 1f);
        assertEquals(1e-4, store.commitAndGet(2, 100, 1, Double.POSITIVE_INFINITY, .02, false, 1f).s, 1e-15);
        assertEquals(1, store.getBin(2, 100).count());
    }

    @Test public void rebinningDoesNotChangeExactIsoModel() throws Exception {
        DynamicNoiseStore store = newStore();
        store.commitAndGet(2, 200, 2e-4, 4e-6, .01, false, 1f);
        store.commitAndGet(2, 50, 5e-5, 2.5e-7, .02, false, 1f);
        assertEquals(2e-4, store.getEstimate(2, 200, false).s, 1e-15);
        assertEquals(4e-6, store.getEstimate(2, 200, false).o, 1e-15);
    }

    @Test public void persistenceRetainsSamplingModeAndModels() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        store.commitAndGet(2, 100, 1e-4, 1e-6, .01, false, 1f);
        store.commitAndGet(2, 100, 2.5e-5, 2.5e-7, .01, true, 1f);
        awaitWrites();
        assertTrue(new File(root, "2.json").isFile());
        assertTrue(new File(root, "2_binned.json").isFile());
        DynamicNoiseStore reloaded = new DynamicNoiseStore(root);
        assertEquals(1e-4, reloaded.getEstimate(2, 100, false).s, 1e-15);
        assertEquals(2.5e-5, reloaded.getEstimate(2, 100, true).s, 1e-15);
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
            assertNull(store.commitAndGet(2, 100, 1e-4, 1e-6, .01, binned, 0f));
            assertFalse(file.exists());
            store.commitAndGet(2, 100, 1e-4, 1e-6, .01, binned, .8f);
            awaitWrites();
            try (java.io.FileReader reader = new java.io.FileReader(file)) {
                com.google.gson.JsonObject saved = com.google.gson.JsonParser.parseReader(reader).getAsJsonObject();
                assertEquals(8, saved.get("version").getAsInt());
                assertEquals(.8f, saved.getAsJsonArray("samples").get(0).getAsJsonObject()
                        .get("confidence").getAsFloat(), 0f);
                assertEquals(1, saved.getAsJsonArray("samples").size());
            }
            DynamicNoiseStore.NoiseEstimate model = new DynamicNoiseStore(root).getEstimate(2, 100, binned);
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
        assertNull(store.getEstimate(2, 50, false));
        assertNull(store.getEstimate(2, 50, true));
    }

    @Test public void resetClearsQueuedSavesAllModesAndCooldown() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        for (int scene = 1; scene <= 20; scene++) {
            store.commitAndGet(2, 100, 1e-4, 1e-6, scene * .01, false, 1f);
            store.commitAndGet(2, 100, 2.5e-5, 2.5e-7, scene * .01, true, 1f);
            store.commitAndGet(3, 200, 2e-4, 4e-6, scene * .01, false, 1f);
        }
        File backup = new File(root, "manual-backup.json");
        try (FileWriter writer = new FileWriter(backup)) { writer.write("keep"); }
        File pending = new File(root, "4_binned.json.tmp");
        try (FileWriter writer = new FileWriter(pending)) { writer.write("stale"); }
        store.resetAll();
        awaitWrites();
        assertNull(store.getEstimate(2, 100, false));
        assertNull(store.getEstimate(2, 100, true));
        assertNull(store.getEstimate(3, 200, false));
        assertFalse(pending.exists());
        assertEquals(1, root.listFiles().length);
        assertTrue(backup.exists());
        DynamicNoiseStore reloaded = new DynamicNoiseStore(root);
        assertNull(reloaded.getEstimate(2, 100, false));
        assertNull(reloaded.getEstimate(2, 100, true));
        // The most recent scene must be eligible again after resetting.
        assertNotNull(store.commitAndGet(2, 100, 8e-5, 8e-7, .20, false, 1f));
        assertEquals(1, store.getBin(2, 100).count());
        assertEquals(8e-5, store.getEstimate(2, 100, false).s, 1e-15);
    }

    @Test public void resetAllowsSameProcessToLoadRestoredModel() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        store.commitAndGet(2, 100, 1e-4, 1e-6, .01, false, 1f);
        awaitWrites();
        File model = new File(root, "2.json");
        byte[] backup = java.nio.file.Files.readAllBytes(model.toPath());
        store.resetAll();
        java.nio.file.Files.write(model.toPath(), backup);
        assertEquals(1e-4, store.getEstimate(2, 100, false).s, 1e-15);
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
