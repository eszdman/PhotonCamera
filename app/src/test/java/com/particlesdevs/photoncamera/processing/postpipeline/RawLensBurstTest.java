package com.particlesdevs.photoncamera.processing.postpipeline;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class RawLensBurstTest {
    @Test public void restoresLegacyCfaColorAndCamera2Noise() throws Exception {
        JSONObject meta = new JSONObject("{\"sensorArrangment\":\"gbrg\",\"exifOrientation\":6,"
                + "\"width\":8160,\"height\":6120,\"whiteLevel\":1023,\"blackLevel\":[64,64,64,64],"
                + "\"colorMatrix1\":[1,0,0,0,1,0,0,0,1],\"referenceIlluminant1\":21}");
        JSONObject sensor = RawLensBurst.sensor(meta);
        assertEquals("GBRG", sensor.getString("cfa"));
        assertEquals(90, RawLensBurst.rotation(meta));
        assertEquals(21, sensor.getInt("illuminant1"));
        assertEquals(1023, sensor.getInt("white_level"));
        JSONObject reference = RawLensBurst.reference(new JSONObject("{\"asShotNeutral\":[0.5,1,0.6],"
                + "\"noiseProfile\":[1,2,3,4,5,6,7,8]}"));
        assertArrayEquals(new float[]{.5f,1,.6f}, CrawColor.read(sensor, reference).neutral(), 1e-6f);
        assertArrayEquals(new float[]{5,6,4,5,3,4}, CrawNoise.camera2(sensor, reference, 2, false), 0);
    }

    @Test public void interleavesFourBoundedShadingPlanes() throws Exception {
        JSONObject frame = new JSONObject("{\"lensShadingMap\":[[1,2],[3,4],[5,6],[7,8]]}");
        assertArrayEquals(new float[]{1,3,5,7,2,4,6,8}, RawLensBurst.gains(frame, 2, 1), 0);
        assertThrows(JSONException.class, () -> RawLensBurst.gains(frame, 2, 2));
        assertThrows(JSONException.class, () -> RawLensBurst.gains(frame, Integer.MAX_VALUE, 2));
    }
}
