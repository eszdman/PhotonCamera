package com.particlesdevs.photoncamera.processing.postpipeline;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class CrawColorTest {
    private static JSONObject profile() throws JSONException {
        return new JSONObject("{\"illuminant1\":17,\"illuminant2\":21,"
                + "\"color_matrix1\":[[11,10],[-2,10],[1,10],[-1,10],[12,10],[-1,10],[0,1],[-4,10],[14,10]],"
                + "\"color_matrix2\":[12,-1,-1,-2,11,1,1,-3,12],"
                + "\"forward_matrix1\":[7,2,1,3,6,1,1,2,7],\"forward_matrix2\":[6,3,1,2,7,1,0,1,9],"
                + "\"calibration1\":[1.1,0,0,0,1,0,0,0,0.95],\"calibration2\":[0.9,0,0,0,1,0,0,0,1.05]}");
    }

    @Test public void stillAndVideoInterpolateTheSameNontrivialProfileBeforeCcm() throws Exception {
        JSONObject sensor = profile().put("bit_depth", 16).put("white_level", 4095)
                .put("black_level", new JSONArray("[64,64,64,64]"));
        JSONObject frame = new JSONObject("{\"as_shot_neutral\":[[1,1],[1,1],[3,5]],\"ccm\":[1,0,0,0,1,0,0,0,1]}");
        CrawVideoCalibration video = new CrawVideoCalibration(sensor, frame, 0);
        sensor.put("white_point", new JSONArray("[1,1,0.6]"));
        frame.put("awb_gains", new JSONArray("[2,1,1,2]")); // Still's selected WB takes precedence.
        CrawColor still = CrawColor.read(sensor, frame);
        // DNG interpolation between A and D65, factor ~0.574, not either endpoint.
        assertArrayEquals(new float[]{.7815685f,.1623173f,.1182501f, .0297302f,.8715235f,.189585f,
                .0432591f,.1447295f,1.3778603f}, still.matrix(), 2e-5f);
        assertArrayEquals(new float[]{2.034467f,-.7273093f,-.3068711f, -.2289921f,1.231759f,-.0028437f,
                -.0085531f,-.153291f,1.161702f}, still.display(), 2e-6f);
        assertArrayEquals(still.matrix(), video.matrix, 0);
        assertArrayEquals(still.display(), video.display, 0);
    }

    @Test public void legacyTransformsStillWorkWithoutSensorCalibration() throws Exception {
        JSONObject sensor = new JSONObject("{\"white_point\":[0.5,1,0.8],"
                + "\"sensor_to_intermediate\":[2,0,0,0,1,0,0,0,1.25],\"intermediate_to_srgb\":[2,-1,0,0,1,0,0,0,1]}");
        JSONObject complete = profile();
        for (var keys = sensor.keys(); keys.hasNext();) {
            String key = keys.next();
            complete.put(key, sensor.get(key));
        }
        for (JSONObject source : new JSONObject[]{sensor, complete}) {
            CrawColor color = CrawColor.read(source, new JSONObject());
            assertArrayEquals(new float[]{2,0,0,0,1,0,0,0,1.25f}, color.matrix(), 0);
            assertArrayEquals(new float[]{2,-1,0,0,1,0,0,0,1}, color.display(), 0);
        }
    }

    @Test public void incompleteProfileUsesOneForwardMatrixThenCcmThenSensorMatrix() throws Exception {
        JSONObject sensor = profile().put("white_point", new JSONArray("[1,1,1]"));
        sensor.remove("calibration1"); // Default identity.
        sensor.put("forward_matrix2", new JSONArray("[[1,0],1,0,0,1,0,0,0,1]"));
        JSONObject frame = new JSONObject("{\"ccm\":[1,0,0,0,1,0,0,0,1]}");
        CrawColor single = CrawColor.read(sensor, frame);
        assertEquals(2.034467f, single.display()[0], 1e-6f);
        sensor.remove("forward_matrix1");
        assertEquals(1, CrawColor.read(sensor, frame).display()[0], 0);
        frame.remove("ccm");
        sensor.put("color_matrix2", new JSONArray("[0,0,0,0,0,0,0,0,0]"));
        CrawColor xyz = CrawColor.read(sensor, frame);
        assertNull(xyz.display());
        assertEquals(1.1f, xyz.matrix()[0], 0);
        sensor.remove("color_matrix1");
        assertThrows(JSONException.class, () -> CrawColor.read(sensor, frame));
    }
}
