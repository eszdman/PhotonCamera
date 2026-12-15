package com.particlesdevs.photoncamera.processing;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.DynamicNoiseStore;
import com.particlesdevs.photoncamera.util.CrawMetadata;
import com.particlesdevs.photoncamera.util.CrawNoiseModel;
import com.particlesdevs.photoncamera.util.CrawWriter;
import java.io.IOException;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class BurstCrawMetadata {
    private static final String[] CFA = {"RGGB", "GRBG", "GBRG", "BGGR"};
    private final CrawMetadata frames = new CrawMetadata();

    BurstCrawMetadata(CameraCharacteristics camera, JSONObject geometry) throws JSONException {
        JSONArray crop = geometry.getJSONArray("crop");
        frames.setGeometry(camera, geometry.getInt("source_width"), geometry.getInt("source_height"),
                crop.getInt(0), crop.getInt(1), crop.getInt(2), crop.getInt(3));
    }

    // Flat CRAW readers expect numbers, not Camera2 numerator/denominator pairs.
    private static JSONArray numbers(JSONArray values) throws JSONException {
        if (values == null) return null;
        JSONArray out = new JSONArray();
        for (int i = 0; i < values.length(); i++) {
            JSONArray ratio = values.optJSONArray(i);
            if (ratio == null) out.put(values.get(i));
            else if (ratio.getDouble(1) == 0) return null;
            else out.put(ratio.getDouble(0) / ratio.getDouble(1));
        }
        return out;
    }

    static void addCompatibilityFields(JSONObject meta) throws JSONException {
        JSONObject sensor = meta.getJSONObject("sensor");
        String cfa = sensor.getString("cfa").toLowerCase(Locale.ROOT);
        meta.put("recordingType", "BURST");
        meta.put("extraData", new JSONObject().put("recordingType", "BURST")
                .put("formatName", "CRAW").put("mediaLayout", "embedded"));
        int rotation = meta.optInt("orientation");
        meta.put("exifOrientation", exifOrientation(rotation));
        if (meta.has("sensorOrientation")) {
            int delta = rotation - meta.getInt("sensorOrientation");
            meta.put("deviceOrientationDegrees", Math.floorMod(
                    "front".equals(meta.optString("lensFacing")) ? -delta : delta, 360));
        }
        meta.put("sensorArrangement", cfa);
        meta.put("sensorArrangment", cfa); // Legacy decoder spelling.
        meta.put("width", sensor.opt("width"));
        meta.put("height", sensor.opt("height"));
        meta.put("bitDepth", sensor.opt("bit_depth"));
        meta.put("activeArray", sensor.opt("active_array"));
        meta.put("blackLevel", sensor.opt("black_level"));
        meta.put("whiteLevel", sensor.opt("white_level"));
        meta.put("asShotNeutral", sensor.opt("white_point"));
        JSONObject camera = meta.getJSONObject("camera");
        meta.put("cameraId", camera.opt("camera_id"));
        meta.put("uniqueCameraModel", camera.optString("make") + " " + camera.optString("model"));
        for (int i = 1; i <= 2; i++) {
            meta.put("colorMatrix" + i, numbers(sensor.optJSONArray("color_matrix" + i)));
            meta.put("forwardMatrix" + i, numbers(sensor.optJSONArray("forward_matrix" + i)));
            meta.put("calibrationMatrix" + i, numbers(sensor.optJSONArray("calibration" + i)));
            meta.put("referenceIlluminant" + i, sensor.opt("illuminant" + i));
        }
    }

    private static int exifOrientation(int rotation) {
        switch (Math.floorMod(rotation, 360)) {
            case 90: return 6;
            case 180: return 3;
            case 270: return 8;
            default: return 1;
        }
    }

    static void addFrameFields(JSONObject meta, ImageSaver.Util.BurstFrame frame) throws JSONException {
        meta.put("width", frame.width).put("height", frame.height);
        meta.put("exifOrientation", exifOrientation(meta.getInt("rotation")));
        meta.put("focalLengthMm", meta.opt("focal_length"));
        meta.put("focusDistanceDiopters", meta.opt("focus_distance"));
        JSONObject controls = meta.optJSONObject("camera2_result");
        if (controls != null) {
            boolean off = controls.optInt("android.control.mode", -1) == CaptureResult.CONTROL_MODE_OFF;
            meta.put("aeMode", off ? 0 : controls.opt("android.control.aeMode"));
            meta.put("awbMode", off ? 0 : controls.opt("android.control.awbMode"));
            meta.put("flashState", controls.opt("android.flash.state"));
            meta.put("exposureCompensationSteps", controls.opt("android.control.aeExposureCompensation"));
            Object zoom = controls.opt("android.control.zoomRatio");
            if (zoom instanceof Number) meta.put("digitalZoomRatio", zoom);
        }
        // RawLens consumes flat S,O pairs in HAL order, not the fitted RGB model.
        JSONArray pairs = meta.optJSONArray("noise_profile");
        if (pairs == null || (pairs.length() != 1 && pairs.length() != 3 && pairs.length() != 4)) return;
        JSONArray flat = new JSONArray();
        for (int i = 0; i < pairs.length(); i++) {
            JSONArray pair = pairs.optJSONArray(i);
            if (pair == null || pair.length() != 2) return;
            for (int j = 0; j < 2; j++) {
                double value = pair.optDouble(j);
                if (!Double.isFinite(value)) return;
                flat.put(value);
            }
        }
        meta.put("noiseProfile", flat);
    }

    // §2.1 readers prefer frame levels when converting normalized noise to stored RAW codes.
    // Still binning sums four pixels; keep the original HAL values in camera2_result.
    static void scaleBinnedLevels(JSONObject meta) throws JSONException {
        if (meta.has("dynamic_white_level")) {
            int white = meta.getInt("dynamic_white_level");
            meta.put("dynamic_white_level", Math.min(65535L, 4L * white));
        }
        JSONArray black = meta.optJSONArray("dynamic_black_level");
        if (black != null) {
            for (int i = 0; i < black.length(); i++) {
                if (!black.isNull(i)) black.put(i, Math.min(65535, 4 * black.getDouble(i)));
            }
        }
    }

    static JSONObject exposure(ImageSaver.Util.BurstFrame f, CaptureResult result) throws JSONException {
        Long ns = result == null ? null : result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = result == null ? null : result.get(CaptureResult.SENSOR_SENSITIVITY);
        return new JSONObject().put("sensor_timestamp_ns", f.timestamp).put("timestamp", f.timestamp)
                .put("exposure_ns", ns == null ? Math.round(f.exposureTime * 1e9) : ns)
                .put("iso", iso == null ? f.iso : iso);
    }

    JSONObject frame(ImageSaver.Util.BurstFrame f, CaptureResult result, long origin, Parameters p,
                 CrawWriter writer) throws JSONException, IOException {
        JSONObject meta = frames.frameObject(result, f.timestamp, origin, p.cameraRotation, writer);
        if (p.binned) scaleBinnedLevels(meta);
        addFrameFields(meta, f);
        meta.put("capture_offset_ns", f.timestamp - origin);
        meta.put("layer_mpy", f.layerMpy);
        JSONObject exposure = exposure(f, result);
        meta.put("timestamp", exposure.getLong("timestamp"));
        meta.put("exposure_ns", exposure.getLong("exposure_ns"));
        meta.put("iso", exposure.getInt("iso"));
        meta.put("exposureTime", meta.getLong("exposure_ns"));
        meta.put("frameDuration", meta.opt("frame_duration_ns"));
        meta.put("focusDistance", meta.opt("focus_distance"));
        meta.put("focalLength", meta.opt("focal_length"));
        meta.put("dynamicBlackLevel", meta.opt("dynamic_black_level"));
        meta.put("dynamicWhiteLevel", meta.opt("dynamic_white_level"));
        JSONArray neutral = numbers(meta.optJSONArray("as_shot_neutral"));
        if (neutral != null) meta.put("asShotNeutral", neutral);
        else putArray(meta, "asShotNeutral", p.whitePoint);
        return meta;
    }

    private static void putArray(JSONObject sensor, String key, Object array) throws JSONException {
        if (array != null) sensor.put(key, new JSONArray(array));
    }

    /** A still burst uses the processed sensor geometry and calibration actually passed to merge. */
    static JSONObject build(CameraCharacteristics c, CaptureResult result, String cameraId,
            Parameters p, double[] noise, long origin, long offset, String captureDateTime, int frameCount,
            int bitDepth)
            throws JSONException {
        int width = p.rawSize.x, height = p.rawSize.y, bin = p.binned ? 2 : 1;
        int sourceWidth = p.fullRawSize == null ? width * bin : p.fullRawSize.x;
        int sourceHeight = p.fullRawSize == null ? height * bin : p.fullRawSize.y;
        int left = p.cropOrigin == null ? 0 : p.cropOrigin.x;
        int top = p.cropOrigin == null ? 0 : p.cropOrigin.y;
        JSONObject meta = CrawMetadata.container(c, result, cameraId, width, height, sourceWidth,
                sourceHeight, top, height * bin, false, p.binned, CrawWriter.STILL_CODEC,
                p.cameraRotation, 0, 0, 0, origin, offset);
        android.util.Rational step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        if (step != null && Double.isFinite(step.doubleValue()))
            meta.put("exposureCompensationStep", step.doubleValue());
        int[] capabilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        boolean logical = false;
        if (capabilities != null) for (int capability : capabilities) {
            if (capability == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
                logical = true;
        }
        meta.put("zoomRatioIsDigital", !logical);
        meta.put("photon_burst_version", 1);
        meta.put("frameCount", frameCount);
        meta.put("timestamp", origin); // RawLens uses the original sensor clock, in nanoseconds.
        if ("UNKNOWN".equals(meta.getJSONObject("sensor").getString("timestamp_source")))
            meta.getJSONObject("timing").put("sync", "estimated_from_capture_callbacks");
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
        sensor.put("bit_depth", bitDepth);
        putArray(sensor, "black_level", p.blackLevel);
        sensor.put("white_level", p.whiteLevel);
        if (p.sensorPix != null) sensor.put("active_array", new JSONArray(new int[]{p.sensorPix.left, p.sensorPix.top,
                p.sensorPix.width(), p.sensorPix.height()}));
        putArray(sensor, "white_point", p.whitePoint);
        putArray(sensor, "sensor_to_intermediate", p.sensorToProPhoto);
        if (p.CCT != null) putArray(sensor, "intermediate_to_srgb", p.CCT.matrixFor(p.whitePoint));
        // Camera2 noise_profile contains per-site pairs. Keep the fitted RGB model separate.
        putArray(sensor, "photon_noise_profile", noise);
        CrawNoiseModel.writeStill(sensor, DynamicNoiseStore.dynamicNoiseStore, p.noiseProfile());
        if (p.gainMap != null && p.mapSize != null) {
            putArray(sensor, "gain_map", p.gainMap);
            sensor.put("gain_map_width", p.mapSize.x).put("gain_map_height", p.mapSize.y);
        }
        addCompatibilityFields(meta);
        return meta;
    }
}
