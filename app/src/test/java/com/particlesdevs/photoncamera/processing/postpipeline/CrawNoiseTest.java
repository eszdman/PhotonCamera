package com.particlesdevs.photoncamera.processing.postpipeline;

import com.particlesdevs.photoncamera.settings.DynamicNoiseStore.ProfileKey;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class CrawNoiseTest {
    @Test public void oldFlatProfilesAreAlreadyInStoredPixelUnits() throws Exception {
        JSONObject sensor = new JSONObject("{\"noise_profile\":[1,2,3,4,5,6]}");
        JSONObject frame = new JSONObject("{\"noise_profile\":[[7,8]]}");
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

    @Test public void localHistoryMatchesPhysicalCameraAndOriginalGeometry() throws Exception {
        JSONObject camera = new JSONObject().put("make", "A").put("model", "B").put("camera_id", "0-2");
        JSONObject geometry = new JSONObject().put("source_width", 8192).put("source_height", 6144).put("binning", 2);
        assertEquals(new ProfileKey(2, 8192, 6144, true), CrawNoise.localProfile(camera, geometry, "A", "B"));
        camera.put("camera_id", "2");
        geometry.put("binning", 1);
        assertEquals(new ProfileKey(2, 8192, 6144, false), CrawNoise.localProfile(camera, geometry, "A", "B"));
        assertNull(CrawNoise.localProfile(camera, geometry, "A", "other"));
        assertNull(CrawNoise.localProfile(camera, null, "A", "B"));
        assertNull(CrawNoise.localProfile(camera.put("camera_id", "external"), geometry, "A", "B"));
    }
}
