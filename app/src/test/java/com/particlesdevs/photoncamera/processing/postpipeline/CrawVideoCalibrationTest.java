package com.particlesdevs.photoncamera.processing.postpipeline;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class CrawVideoCalibrationTest {
    @Test public void raw10ScalesLevelsAndFoldsWhiteBalanceIntoCcmColumns() throws Exception {
        JSONObject sensor = new JSONObject("{\"bit_depth\":10,\"white_level\":65535}");
        JSONObject frame = new JSONObject("{\"dynamic_white_level\":4095,\"dynamic_black_level\":[64,66,68,70],"
                + "\"awb_gains\":[2,1,1,4],\"lshd_ref\":5,"
                + "\"ccm\":[[5,4],[-1,4],[0,1],[0,1],[1,1],[0,1],[0,1],[-1,2],[3,2]],"
                + "\"noise_profile\":[[1,2],[3,4],[5,6],[7,8]]}");
        CrawVideoCalibration result = new CrawVideoCalibration(sensor, frame, 1);
        assertEquals(1023, result.white);
        assertEquals(66f*1023/4095, result.black[1], 1e-5f);
        assertArrayEquals(new float[]{.5f,1,.25f}, result.neutral, 0);
        assertArrayEquals(new float[]{2.5f,-.25f,0,0,1,0,0,-.5f,6}, result.matrix, 0);
        assertArrayEquals(new float[]{3,4,4,5,5,6}, result.noise, 0);
        assertEquals(5, result.shadingId);
    }

    @Test public void raw16UsesRecordedSensorTransformAndRationalNeutral() throws Exception {
        JSONObject sensor = new JSONObject("{\"bit_depth\":16,\"white_level\":4095,\"black_level\":[64,65,66,67],"
                + "\"color_matrix1\":[1,0,0,0,1,0,0,0,1]}");
        JSONObject frame = new JSONObject("{\"as_shot_neutral\":[[1,4],[1,2],[1,3]]}");
        CrawVideoCalibration result = new CrawVideoCalibration(sensor, frame, 0);
        assertEquals(4095, result.white);
        assertEquals(66, result.black[2], 0);
        assertArrayEquals(new float[]{.5f,1,2f/3}, result.neutral, 1e-6f);
        assertNull(result.display);
        assertEquals(0, result.shadingId);
        frame.remove("as_shot_neutral");
        assertThrows(JSONException.class, () -> new CrawVideoCalibration(sensor, frame, 0));
    }
}
