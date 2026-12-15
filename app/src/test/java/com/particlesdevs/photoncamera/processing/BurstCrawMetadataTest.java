package com.particlesdevs.photoncamera.processing;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class BurstCrawMetadataTest {
    @Test public void timestampRetainsSensorNanosecondsWithoutCameraResult() throws Exception {
        long timestamp = 9_007_199_254_740_993L;
        ImageSaver.Util.BurstFrame frame = new ImageSaver.Util.BurstFrame(
                null, 0, 16, 16, 100, 0.005, 1, timestamp);
        JSONObject json = new JSONObject(BurstCrawMetadata.exposure(frame, null).toString());
        assertEquals(timestamp, json.getLong("timestamp"));
        assertEquals(json.getLong("sensor_timestamp_ns"), json.getLong("timestamp"));
    }

    @Test public void binnedNoiseUsesStoredFrameLevelsAndFallsBackToSensorWhenMissing() throws Exception {
        JSONObject meta = new JSONObject().put("dynamic_black_level", new JSONArray("[61.5,62,63,64]"))
                .put("dynamic_white_level", 4095);
        BurstCrawMetadata.scaleBinnedLevels(meta);
        assertEquals("[246,248,252,256]", meta.getJSONArray("dynamic_black_level").toString());
        assertEquals(16380, meta.getInt("dynamic_white_level"));
        JSONObject partial = new JSONObject().put("dynamic_white_level", 65535);
        BurstCrawMetadata.scaleBinnedLevels(partial);
        assertEquals(65535, partial.getInt("dynamic_white_level"));
        assertFalse(partial.has("dynamic_black_level"));
    }

    @Test public void frameAliasesPreserveNoisePairOrderAndManualControls() throws Exception {
        ImageSaver.Util.BurstFrame frame = new ImageSaver.Util.BurstFrame(
                null, 0, 32, 16, 100, 0.005, 1, 123);
        JSONObject controls = new JSONObject().put("android.control.mode", 0)
                .put("android.control.aeMode", 1).put("android.control.awbMode", 1)
                .put("android.flash.state", 3).put("android.control.zoomRatio", 1.5)
                .put("android.control.aeExposureCompensation", -2);
        JSONObject meta = new JSONObject().put("rotation", 90).put("camera2_result", controls)
                .put("focal_length", 5).put("focus_distance", 0.5)
                .put("noise_profile", new JSONArray("[[1,2],[3,4],[5,6],[7,8]]"));
        BurstCrawMetadata.addFrameFields(meta, frame);
        assertEquals(32, meta.getInt("width"));
        assertEquals(16, meta.getInt("height"));
        assertEquals(6, meta.getInt("exifOrientation"));
        assertEquals(0, meta.getInt("aeMode"));
        assertEquals(0, meta.getInt("awbMode"));
        assertEquals(3, meta.getInt("flashState"));
        assertEquals(1.5, meta.getDouble("digitalZoomRatio"), 0);
        assertEquals(-2, meta.getInt("exposureCompensationSteps"));
        assertEquals(5, meta.getDouble("focalLengthMm"), 0);
        assertEquals(0.5, meta.getDouble("focusDistanceDiopters"), 0);
        assertEquals("[1,2,3,4,5,6,7,8]", meta.getJSONArray("noiseProfile").toString());
        JSONObject missing = new JSONObject().put("rotation", 270)
                .put("noise_profile", new JSONArray("[[1,null]]"));
        BurstCrawMetadata.addFrameFields(missing, frame);
        assertFalse(missing.has("noiseProfile"));
        assertFalse(missing.has("flashState"));
        assertEquals(8, missing.getInt("exifOrientation"));
    }

    @Test public void flatFieldsFollowStoredCalibrationWithoutReplacingRationals() throws Exception {
        JSONArray matrix = new JSONArray();
        for (int i = 0; i < 9; i++) matrix.put(new JSONArray().put(i - 2).put(4));
        JSONObject sensor = new JSONObject().put("cfa", "GBRG").put("color_matrix1", matrix)
                .put("black_level", new JSONArray("[61.5,62,63,64]"))
                .put("white_level", 4095).put("illuminant1", 21);
        JSONObject meta = new JSONObject().put("sensor", sensor).put("camera", new JSONObject()
                .put("make", "Test").put("model", "Camera").put("camera_id", "3"));
        meta.put("orientation", 0).put("sensorOrientation", 90).put("lensFacing", "back");
        BurstCrawMetadata.addCompatibilityFields(meta);
        assertEquals("BURST", meta.getString("recordingType"));
        assertEquals("BURST", meta.getJSONObject("extraData").getString("recordingType"));
        assertEquals(1, meta.getInt("exifOrientation"));
        assertEquals(270, meta.getInt("deviceOrientationDegrees"));
        meta.put("lensFacing", "front");
        BurstCrawMetadata.addCompatibilityFields(meta);
        assertEquals(90, meta.getInt("deviceOrientationDegrees"));
        assertEquals("gbrg", meta.getString("sensorArrangement"));
        assertEquals("gbrg", meta.getString("sensorArrangment"));
        assertEquals("GBRG", sensor.getString("cfa"));
        assertEquals(61.5, meta.getJSONArray("blackLevel").getDouble(0), 0);
        assertEquals(4095, meta.getInt("whiteLevel"));
        assertEquals(-0.5, meta.getJSONArray("colorMatrix1").getDouble(0), 0);
        assertEquals(-2, sensor.getJSONArray("color_matrix1").getJSONArray(0).getInt(0));
        assertEquals(21, meta.getInt("referenceIlluminant1"));
        assertFalse(meta.has("colorMatrix2"));
        assertEquals("Test Camera", meta.getString("uniqueCameraModel"));
    }
}
