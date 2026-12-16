package com.particlesdevs.photoncamera.util;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class CrawDefectsTest {
    @Test public void commonMapAndLongExposureAdditionsAreDisjointAndOrdered() throws Exception {
        CrawDefects d = new CrawDefects(16, 16, 0, 0, false, false,
                new long[]{3, 7, 5, 9, 1, 4, 3, 7, 4, 16, 0, 5, 1, 1, 10, 2, 1, 11});
        JSONObject sensor = new JSONObject();
        d.writeCommon(sensor, 5);
        assertEquals("[[9,1],[3,7]]", sensor.getJSONArray("hot_pixels").toString());
        JSONObject frame = new JSONObject().put("exposure_ns", 5);
        d.writeFrame(frame, null);
        assertFalse(frame.has("hot_pixels"));
        frame.put("exposure_ns", 10);
        d.writeFrame(frame, null);
        assertEquals("[[1,1]]", frame.getJSONArray("hot_pixels").toString());
    }

    @Test public void videoUsesMatchedExposureAndSamePhaseBinning() throws Exception {
        assertTrue(CrawDefects.project(-1, true) < 0);
        for (int i = 0; i < 8; i++) {
            assertEquals(i, CrawDefects.project(i, false));
            assertEquals(i, CrawDefects.project(i / 2 * 4 + i % 2, true));
            assertEquals(i, CrawDefects.project(i / 2 * 4 + i % 2 + 2, true));
        }
        CrawDefects d = new CrawDefects(8, 8, 0, 4, true, false, new long[]{2, 2, 8, 2, -1, 1});
        JSONObject frame = new JSONObject();
        d.writeFrame(frame, null);
        assertFalse(frame.has("hot_pixels"));
        d.writeFrame(frame.put("exposure_ns", 8), null);
        assertEquals("[[2,2]]", frame.getJSONArray("hot_pixels").toString());
    }
}
