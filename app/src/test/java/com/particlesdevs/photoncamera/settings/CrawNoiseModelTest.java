package com.particlesdevs.photoncamera.settings;

import com.particlesdevs.photoncamera.settings.DynamicNoiseStore.ProfileKey;
import com.particlesdevs.photoncamera.util.CrawNoiseModel;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.*;

public class CrawNoiseModelTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final ProfileKey RAW = new ProfileKey(2, 4096, 3072, false);
    private static final ProfileKey BINNED = new ProfileKey(2, 4096, 3072, true);

    @After public void finishPersistence() throws Exception {
        DynamicNoiseStoreTest.awaitWrites();
    }

    @Test public void tableUsesAppliedEstimatesAtDistinctActiveIsosAfterReload() throws Exception {
        File root = temporary.newFolder();
        DynamicNoiseStore store = new DynamicNoiseStore(root);
        store.commitAndGet(RAW, 400, 4e-4, 0, .01, 1f);
        store.commitAndGet(RAW, 125, 2e-4, 3e-6, .01, .9f);
        store.commitAndGet(RAW, 100, 1e-4, 1e-6, .01, 1f);
        store.commitAndGet(RAW, 100, 1.5e-4, 1e-6, .02, .8f);
        store.commitAndGet(RAW, 50, 1e-4, 1e-6, .01, .79f);
        DynamicNoiseStoreTest.awaitWrites();

        JSONObject sensor = new JSONObject().put("noise_profile", new JSONArray("[[1,2]]"))
                .put("photon_noise_profile", new JSONArray("[1,2,3,4,5,6]"));
        CrawNoiseModel.writeStill(sensor, new DynamicNoiseStore(root), RAW);
        JSONObject model = new JSONObject(sensor.toString()).getJSONObject("noise_model");
        assertEquals("iso_table", model.getString("type"));
        assertEquals("estimated", model.getString("source"));
        assertEquals("normalized", model.getString("units"));
        JSONArray entries = model.getJSONArray("entries");
        int[] isos = {100, 125, 400};
        assertEquals(isos.length, entries.length());
        for (int i = 0; i < isos.length; i++) {
            JSONObject row = entries.getJSONObject(i);
            assertEquals(isos[i], row.getInt("iso"));
            var expected = store.getEstimate(RAW, isos[i]);
            assertEquals(expected.s, row.getDouble("gain"), 1e-15);
            assertEquals(expected.o, row.getDouble("read_var"), 1e-15);
            assertEquals(3, row.length());
        }
        assertEquals("[[1,2]]", sensor.getJSONArray("noise_profile").toString());
        assertEquals("[1,2,3,4,5,6]", sensor.getJSONArray("photon_noise_profile").toString());
    }

    @Test public void adjacentIsoStepSurvivesOnceEachSideHasLocalSupport() throws Exception {
        DynamicNoiseStore store = new DynamicNoiseStore(temporary.newFolder());
        for (int i = 1; i <= 7; i++) {
            store.commitAndGet(RAW, 199, 1.99e-4, 3.9601e-6, i * .01, 1f);
        }
        // A single sample cannot displace six neighbors on the other side of the step.
        var first = store.commitAndGet(RAW, 200, 2e-4, 1e-6, .01, 1f);
        assertEquals(4e-6, first.o, 1e-15);
        for (int i = 2; i <= 4; i++) {
            store.commitAndGet(RAW, 200, 2e-4, 1e-6, i * .01, 1f);
        }
        assertEquals(3.9601e-6, store.getEstimate(RAW, 199).o, 1e-15);
        assertEquals(1e-6, store.getEstimate(RAW, 200).o, 1e-15);
        JSONObject sensor = new JSONObject();
        CrawNoiseModel.writeStill(sensor, store, RAW);
        JSONArray rows = sensor.getJSONObject("noise_model").getJSONArray("entries");
        assertEquals(2, rows.length());
        assertEquals(199, rows.getJSONObject(0).getInt("iso"));
        assertEquals(3.9601e-6, rows.getJSONObject(0).getDouble("read_var"), 1e-15);
        assertEquals(200, rows.getJSONObject(1).getInt("iso"));
        assertEquals(1e-6, rows.getJSONObject(1).getDouble("read_var"), 1e-15);
    }

    @Test public void videoProjectsSourceVarianceButStillUsesItsOwnBinnedProfile() throws Exception {
        DynamicNoiseStore store = new DynamicNoiseStore(temporary.newFolder());
        store.commitAndGet(RAW, 100, 4e-4, 8e-7, .01, 1f);
        store.commitAndGet(BINNED, 100, 3e-5, 5e-8, .01, 1f);
        JSONObject still = new JSONObject();
        CrawNoiseModel.writeStill(still, store, BINNED);
        JSONObject row = still.getJSONObject("noise_model").getJSONArray("entries").getJSONObject(0);
        assertEquals(3e-5, row.getDouble("gain"), 0);
        assertEquals(5e-8, row.getDouble("read_var"), 0);
        for (boolean bin : new boolean[]{true, false}) {
            JSONObject video = new JSONObject();
            CrawNoiseModel.writeVideo(video, store, "0-2", 4096, 3072, bin);
            row = video.getJSONObject("noise_model").getJSONArray("entries").getJSONObject(0);
            assertEquals(bin ? 1e-4 : 4e-4, row.getDouble("gain"), 0);
            assertEquals(bin ? 2e-7 : 8e-7, row.getDouble("read_var"), 0);
        }
    }

    @Test public void noMatchingProfileLeavesPlatformFallbackAlone() throws Exception {
        DynamicNoiseStore store = new DynamicNoiseStore(temporary.newFolder());
        store.commitAndGet(RAW, 100, 4e-4, 8e-7, .01, 1f);
        JSONObject sensor = new JSONObject().put("noise_profile", new JSONArray("[[1,2]]"));
        CrawNoiseModel.writeStill(sensor, store, BINNED);
        CrawNoiseModel.writeVideo(sensor, store, "2", 2048, 1536, false);
        CrawNoiseModel.writeVideo(sensor, store, "0-1", 4096, 3072, false);
        CrawNoiseModel.writeVideo(sensor, store, "external", 4096, 3072, false);
        assertFalse(sensor.has("noise_model"));
        assertTrue(sensor.has("noise_profile"));
    }
}
