package com.particlesdevs.photoncamera.processing.postpipeline;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class CrawHotPixelsTest {
    @Test public void optionalMapNeverCoercesInvalidCoordinates() throws Exception {
        assertNull(CrawHotPixels.coordinates(new JSONObject()));
        JSONObject data = new JSONObject("{\"hot_pixels\":[[0,1],[-2,3],null,[3],{},[1,2,3],[1.1,2],"
                + "[\"5\",6],[4294967296,0],[2,3]]}");
        assertArrayEquals(new int[]{0,1,2,3}, CrawHotPixels.coordinates(data));
    }
}
