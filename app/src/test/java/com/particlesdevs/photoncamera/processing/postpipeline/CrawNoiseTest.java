package com.particlesdevs.photoncamera.processing.postpipeline;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class CrawNoiseTest {
    @Test public void oldFlatProfilesAreAlreadyInStoredPixelUnits() throws Exception {
        JSONObject sensor = new JSONObject("{\"noise_profile\":[1,2,3,4,5,6]}");
        JSONObject frame = new JSONObject("{\"noise_profile\":[[7,8]]}");
        assertNull(CrawNoise.table(sensor, 3200, 3));
        assertArrayEquals(new float[]{1,2,3,4,5,6}, CrawNoise.still(sensor, frame, 3, true), 0);
        sensor.put("photon_noise_profile", new JSONArray("[2,0,3,0,4,0]"));
        assertArrayEquals(new float[]{2,0,3,0,4,0}, CrawNoise.still(sensor, frame, 3, true), 0);
    }

    @Test public void stillUsesAnchorCamera2PairsBeforeTakePairsIfFlatProfileMissing() throws Exception {
        JSONObject sensor = new JSONObject("{\"noise_profile\":[[1,2],[3,4],[5,6],[7,8]]}");
        JSONObject frame = new JSONObject("{\"noise_profile\":[[4,8],[12,16],[20,24],[28,32]]}");
        assertArrayEquals(new float[]{3,4,4,5,5,6}, CrawNoise.still(sensor, frame, 1, true), 0);
        frame.remove("noise_profile");
        assertArrayEquals(new float[]{7,8,4,5,1,2}, CrawNoise.still(sensor, frame, 3, false), 0);
    }

    @Test public void incompleteProfilesCannotPartiallyPopulateFallback() throws Exception {
        JSONObject sensor = new JSONObject("{\"photon_noise_profile\":[0,0,0,0,0,0],\"noise_profile\":[[2,3]]}");
        JSONObject frame = new JSONObject("{\"noise_profile\":[[1,2],[3,4],[5,6],[-1,8]]}");
        assertArrayEquals(new float[]{2,3,2,3,2,3}, CrawNoise.still(sensor, frame, 0, false), 0);
        assertArrayEquals(new float[6], CrawNoise.still(new JSONObject(), frame, 0, false), 0);
        assertArrayEquals(new float[6], CrawNoise.still(new JSONObject(), new JSONObject(), 0, false), 0);
    }

    private static JSONObject table(String entries) throws Exception {
        return new JSONObject("{\"noise_model\":{\"type\":\"iso_table\",\"units\":\"normalized\",\"entries\":" + entries + "}}");
    }

    @Test public void normalizedTableInterpolatesAtReferenceIsoAndClampsEndpoints() throws Exception {
        JSONObject sensor = table("[{\"iso\":100,\"gain\":0.0001,\"read_var\":1e-6},"
                + "{\"iso\":300,\"gain\":0.0003,\"read_var\":9e-6}]");
        assertArrayEquals(new float[]{1e-4f,1e-6f}, CrawNoise.table(sensor, 50, 0), 0);
        assertArrayEquals(new float[]{2e-4f,5e-6f}, CrawNoise.table(sensor, 200, 0), 0);
        assertArrayEquals(new float[]{3e-4f,9e-6f}, CrawNoise.table(sensor, 3200, 0), 0);
    }

    @Test public void perCellTableCombinesGreenSitesBeforeAveragingRgb() throws Exception {
        JSONObject sensor = table("[{\"iso\":400,\"gain\":[1,3,5,15],\"read_var\":0}]");
        assertArrayEquals(new float[]{20f/3,0}, CrawNoise.table(sensor, 400, 0), 0);
        assertArrayEquals(new float[]{16f/3,0}, CrawNoise.table(sensor, 400, 1), 0);
    }

    @Test public void malformedOrUnsupportedTableIsNotAPrior() throws Exception {
        String row = "{\"iso\":100,\"gain\":0.0001,\"read_var\":1e-6}";
        assertNull(CrawNoise.table(table("[]"), 100, 0));
        assertNull(CrawNoise.table(table("[" + row + "," + row + "]"), 100, 0));
        assertNull(CrawNoise.table(table("[{\"iso\":100,\"gain\":1,\"read_var\":-1}]"), 100, 0));
        JSONObject sensor = table("[" + row + "]");
        sensor.getJSONObject("noise_model").put("units", "raw");
        assertNull(CrawNoise.table(sensor, 100, 0));
    }
}
