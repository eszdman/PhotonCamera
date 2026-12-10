package com.particlesdevs.photoncamera.processing;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.util.CrawMetadata;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class BurstCrawMetadata {
    private static final String[] CFA = {"RGGB", "GRBG", "GBRG", "BGGR"};
    private BurstCrawMetadata() {}

    private static void putArray(JSONObject sensor, String key, Object array) throws JSONException {
        if (array != null) sensor.put(key, new JSONArray(array));
    }

    /** A still burst uses the processed sensor geometry and calibration actually passed to merge. */
    static String build(CameraCharacteristics c, CaptureResult result, String cameraId,
            Parameters p, double[] noise, long origin, String captureDateTime, int frameCount)
            throws JSONException {
        int width = p.rawSize.x, height = p.rawSize.y, bin = p.binned ? 2 : 1;
        int sourceWidth = p.fullRawSize == null ? width * bin : p.fullRawSize.x;
        int sourceHeight = p.fullRawSize == null ? height * bin : p.fullRawSize.y;
        int left = p.cropOrigin == null ? 0 : p.cropOrigin.x;
        int top = p.cropOrigin == null ? 0 : p.cropOrigin.y;
        JSONObject meta = new JSONObject(CrawMetadata.container(c, result, cameraId, width, height, sourceWidth,
                sourceHeight, top, height * bin, false, p.binned, 1, p.cameraRotation, 0, 0, 0, origin, 0));
        meta.put("photon_burst_version", 1);
        meta.put("capture_datetime", captureDateTime);
        meta.put("image_description", p.burstInputDescription(frameCount));
        meta.put("xmp", ProcessingXmp.burstInputPacket("CRAW", frameCount));
        // Store the selected lens values, not just the camera's available-lens arrays.
        JSONObject lens = meta.getJSONObject("lens");
        if (Float.isFinite(p.aperture) && p.aperture > 0) lens.put("aperture", p.aperture);
        if (Float.isFinite(p.focalLength) && p.focalLength > 0) lens.put("focal_length", p.focalLength);
        meta.remove("audio");
        meta.getJSONObject("capture_geometry").put("crop", new JSONArray(new int[]{left, top, width * bin, height * bin}));
        JSONObject sensor = meta.getJSONObject("sensor");
        sensor.put("cfa", CFA[p.cfaPattern]);
        putArray(sensor, "black_level", p.blackLevel);
        sensor.put("white_level", p.whiteLevel);
        if (p.sensorPix != null) sensor.put("active_array", new JSONArray(new int[]{p.sensorPix.left, p.sensorPix.top,
                p.sensorPix.width(), p.sensorPix.height()}));
        putArray(sensor, "white_point", p.whitePoint);
        putArray(sensor, "sensor_to_intermediate", p.sensorToProPhoto);
        if (p.CCT != null) putArray(sensor, "intermediate_to_srgb", p.CCT.matrixFor(p.whitePoint));
        sensor.remove("noise_profile");
        putArray(sensor, "noise_profile", noise);
        if (p.gainMap != null && p.mapSize != null) {
            putArray(sensor, "gain_map", p.gainMap);
            sensor.put("gain_map_width", p.mapSize.x).put("gain_map_height", p.mapSize.y);
        }
        return meta.toString();
    }
}
