package com.particlesdevs.photoncamera.processing.postpipeline;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/** Translate the flat RawLens-Burst META and reference FRAM into still calibration fields. */
final class RawLensBurst {
    private RawLensBurst() {}

    static JSONObject sensor(JSONObject meta) throws JSONException {
        String cfa = meta.optString("sensorArrangement", meta.optString("sensorArrangment"));
        JSONObject sensor = new JSONObject().put("width", meta.getInt("width"))
                .put("height", meta.getInt("height")).put("cfa", cfa.toUpperCase(Locale.ROOT))
                .put("black_level", meta.getJSONArray("blackLevel"))
                .put("white_level", meta.getInt("whiteLevel"));
        for (int i = 1; i <= 2; i++) {
            sensor.put("color_matrix" + i, meta.opt("colorMatrix" + i));
            sensor.put("forward_matrix" + i, meta.opt("forwardMatrix" + i));
            sensor.put("calibration" + i, meta.opt("calibrationMatrix" + i));
            sensor.put("illuminant" + i, meta.opt("referenceIlluminant" + i));
        }
        return sensor;
    }

    static int rotation(JSONObject meta) throws JSONException {
        return switch (meta.optInt("exifOrientation", 1)) {
            case 1 -> 0;
            case 6 -> 90;
            case 3 -> 180;
            case 8 -> 270;
            default -> throw new JSONException("Unsupported RawLens orientation");
        };
    }

    static JSONObject reference(JSONObject frame) throws JSONException {
        JSONObject result = new JSONObject().put("as_shot_neutral", frame.getJSONArray("asShotNeutral"));
        JSONArray flat = frame.optJSONArray("noiseProfile");
        if (flat != null && (flat.length() == 2 || flat.length() == 6 || flat.length() == 8)) {
            JSONArray pairs = new JSONArray();
            for (int i = 0; i < flat.length(); i += 2)
                pairs.put(new JSONArray().put(flat.get(i)).put(flat.get(i + 1)));
            result.put("noise_profile", pairs);
        }
        return result;
    }

    // RawLens stores four planes; post and merged DNG expect interleaved Camera2 channels.
    static float[] gains(JSONObject frame, int width, int height) throws JSONException {
        JSONArray planes = frame.getJSONArray("lensShadingMap");
        if (planes.length() != 4 || width < 1 || height < 1 || (long) width * height > 65536)
            throw new JSONException("Invalid RawLens shading map");
        int sites = width * height;
        float[] gains = new float[4 * sites];
        for (int channel = 0; channel < 4; channel++) {
            JSONArray plane = planes.getJSONArray(channel);
            if (plane.length() != sites) throw new JSONException("Invalid RawLens shading plane");
            for (int i = 0; i < sites; i++) gains[4 * i + channel] = (float) plane.getDouble(i);
        }
        return gains;
    }
}
