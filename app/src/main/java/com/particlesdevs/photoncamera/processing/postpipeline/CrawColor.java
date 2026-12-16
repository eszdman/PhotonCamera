package com.particlesdevs.photoncamera.processing.postpipeline;

import com.particlesdevs.photoncamera.processing.render.Converter;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Color transforms for the merge reference, independent of the currently open camera. */
record CrawColor(float[] neutral, float[] matrix, float[] display) {
    private static final float[] IDENTITY = {1,0,0, 0,1,0, 0,0,1};

    static CrawColor read(JSONObject sensor, JSONObject frame) throws JSONException {
        float[] neutral = whitePoint(sensor, frame);
        // A legacy still may have a custom profile not represented by its Camera2 matrices.
        float[] camera = matrix(sensor, "sensor_to_intermediate");
        float[] display = matrix(sensor, "intermediate_to_srgb");
        if (camera != null && display != null) return new CrawColor(neutral, camera, display);

        float[] color1 = matrix(sensor, "color_matrix1"), color2 = matrix(sensor, "color_matrix2");
        float[] forward1 = matrix(sensor, "forward_matrix1"), forward2 = matrix(sensor, "forward_matrix2");
        float[] calibration1 = calibration(sensor, "calibration1"), calibration2 = calibration(sensor, "calibration2");
        int ref1 = sensor.optInt("illuminant1", -1), ref2 = sensor.optInt("illuminant2", -1);
        if (color1 != null && color2 != null && forward1 != null && forward2 != null
                && calibration1 != null && calibration2 != null && ref1 != ref2) {
            CrawColor result = interpolate(neutral, ref1, ref2, calibration1, calibration2,
                    color1, color2, forward1, forward2);
            if (result != null) return result;
        }

        // A single D50 forward matrix already describes balanced camera RGB -> XYZ.
        if (forward1 != null && calibration1 != null || forward2 != null && calibration2 != null) {
            boolean first = forward1 != null && calibration1 != null;
            CrawColor result = interpolate(neutral, 0, 0, first ? calibration1 : calibration2, null,
                    null, null, first ? forward1 : forward2, null);
            if (result != null) return result;
        }
        float[] ccm = matrix(frame, "ccm");
        if (ccm != null) {
            // Camera2's CCM acts on balanced RGB; post expects WB folded into the transform.
            for (int i = 0; i < 9; i++) ccm[i] /= neutral[i % 3];
            if (usable(ccm)) return new CrawColor(neutral, ccm, IDENTITY.clone());
        }
        // A null display tells native post to adapt the XYZ -> camera matrix as for DNG.
        if (color2 != null || color1 != null) return new CrawColor(neutral, color2 != null ? color2 : color1, null);
        throw new JSONException("Missing usable CRAW color transform");
    }

    private static CrawColor interpolate(float[] neutral, int ref1, int ref2, float[] calibration1,
            float[] calibration2, float[] color1, float[] color2, float[] forward1, float[] forward2) {
        float[] camera = new float[9], display = new float[9];
        try {
            Converter.interpolateColor(ref1, ref2, calibration1, calibration2, color1, color2,
                    forward1, forward2, neutral, camera, display);
        } catch (IllegalArgumentException invalidProfile) {
            return null; // Unrecognized illuminant or singular interpolated calibration.
        }
        return usable(camera) && usable(display) ? new CrawColor(neutral, camera, display) : null;
    }

    private static float[] whitePoint(JSONObject sensor, JSONObject frame) throws JSONException {
        float[] neutral = values(sensor, "white_point", 3);
        if (positive(neutral)) return neutral; // The still's selected white point includes manual overrides.
        float[] gains = values(frame, "awb_gains", 4);
        neutral = positive(gains) ? new float[]{1 / gains[0], 2 / (gains[1] + gains[2]), 1 / gains[3]}
                : values(frame, "as_shot_neutral", 3);
        if (!positive(neutral)) throw new JSONException("Missing CRAW white balance");
        float peak = Math.max(neutral[0], Math.max(neutral[1], neutral[2]));
        for (int i = 0; i < 3; i++) neutral[i] /= peak;
        if (!positive(neutral)) throw new JSONException("Invalid CRAW white balance");
        return neutral;
    }

    private static boolean positive(float[] values) {
        if (values == null) return false;
        for (float v : values) if (!(v > 0) || !Float.isFinite(v) || !Float.isFinite(1 / v)) return false;
        return true;
    }

    private static float[] calibration(JSONObject sensor, String key) {
        return sensor.isNull(key) ? IDENTITY : matrix(sensor, key);
    }

    private static float[] matrix(JSONObject object, String key) {
        float[] matrix = values(object, key, 9);
        return matrix != null && usable(matrix) ? matrix : null;
    }

    private static boolean usable(float[] matrix) {
        for (float v : matrix) if (!Float.isFinite(v)) return false;
        return Converter.invert(matrix, new float[9]);
    }

    // Camera2 transforms and neutrals use [numerator, denominator] pairs; others use numbers.
    static float[] values(JSONObject object, String key, int count) {
        JSONArray a = object.optJSONArray(key);
        if (a == null || a.length() != count) return null;
        float[] result = new float[count];
        for (int i = 0; i < count; i++) {
            JSONArray ratio = a.optJSONArray(i);
            if (ratio != null && ratio.length() != 2) return null;
            result[i] = (float) (ratio == null ? a.optDouble(i) : ratio.optDouble(0) / ratio.optDouble(1));
            if (!Float.isFinite(result[i])) return null;
        }
        return result;
    }
}
