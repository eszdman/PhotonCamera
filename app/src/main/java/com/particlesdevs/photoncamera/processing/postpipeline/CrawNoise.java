package com.particlesdevs.photoncamera.processing.postpipeline;

import org.json.JSONArray;
import org.json.JSONObject;

/** File-only noise calibration. All coefficients describe one normalized, stored RAW frame. */
final class CrawNoise {
    private CrawNoise() {}

    // The merge uses the RGB mean, with the two green sites combined first.
    private static int channel(int site, int cfa) {
        int color = site ^ cfa;
        return color == 0 ? 0 : color == 3 ? 4 : 2;
    }

    static float[] still(JSONObject sensor, JSONObject frame, int cfa, boolean binned) {
        float[] model = flat(sensor.optJSONArray("photon_noise_profile"));
        // Older bursts put the flat RGB model in the Camera2 per-site field.
        if (model == null) model = flat(sensor.optJSONArray("noise_profile"));
        return model != null ? model : camera2(sensor, frame, cfa, binned);
    }

    private static float[] flat(JSONArray values) {
        if (values == null || values.length() != 6) return null;
        float[] rgb = new float[6];
        for (int i = 0; i < rgb.length; i++) {
            float v = (float) values.optDouble(i, Double.NaN);
            if (!Float.isFinite(v) || v < 0 || (i % 2 == 0 && v == 0)) return null;
            rgb[i] = v;
        }
        return rgb;
    }

    /** Camera2 profiles are in source sensor units, unlike PhotonCamera's flat RGB profile. */
    static float[] camera2(JSONObject sensor, JSONObject frame, int cfa, boolean binned) {
        float[] model = pairs(frame.optJSONArray("noise_profile"), cfa);
        if (model == null) model = pairs(sensor.optJSONArray("noise_profile"), cfa);
        if (model == null) return new float[6];
        if (binned) for (int i = 0; i < model.length; i++) model[i] *= .25f;
        return model;
    }

    private static float[] pairs(JSONArray sites, int cfa) {
        if (sites == null) return null;
        int count = sites.length();
        if (count != 1 && count != 3 && count != 4) return null;
        float[] rgb = new float[6];
        for (int i = 0; i < count; i++) {
            JSONArray pair = sites.optJSONArray(i);
            if (pair == null || pair.length() != 2) return null;
            int index = count == 4 ? channel(i, cfa) : 2 * i;
            for (int j = 0; j < 2; j++) {
                float v = (float) pair.optDouble(j, Double.NaN);
                if (!Float.isFinite(v) || v < 0 || (j == 0 && v == 0)) return null;
                rgb[index + j] += count == 4 && index == 2 ? v / 2 : v;
            }
        }
        if (count == 1) {
            rgb[2] = rgb[4] = rgb[0];
            rgb[3] = rgb[5] = rgb[1];
        }
        return rgb;
    }

    /** §2.1: clamp at endpoints and interpolate each variance coefficient in linear ISO. */
    static float[] table(JSONObject sensor, int iso, int cfa) {
        JSONObject model = sensor.optJSONObject("noise_model");
        if (model == null || iso <= 0 || !"iso_table".equals(model.optString("type"))
                || !"normalized".equals(model.optString("units"))) return null;
        JSONArray rows = model.optJSONArray("entries");
        if (rows == null) return null;
        double prevIso = 0, prevS = 0, prevO = 0;
        float[] result = null;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) return null;
            double at = row.optDouble("iso", Double.NaN);
            double s = coefficient(row, "gain", cfa), o = coefficient(row, "read_var", cfa);
            if (!(at > prevIso && at <= Integer.MAX_VALUE && at == Math.rint(at))
                    || !(s > 0 && s <= Float.MAX_VALUE && o >= 0 && o <= Float.MAX_VALUE)) return null;
            if (result == null && (iso <= at || i == rows.length() - 1)) {
                double t = i == 0 || iso >= at ? 1 : (iso - prevIso) / (at - prevIso);
                result = new float[]{(float) ((1-t)*prevS + t*s), (float) ((1-t)*prevO + t*o)};
            }
            prevIso = at;
            prevS = s;
            prevO = o;
        }
        return result;
    }

    private static double coefficient(JSONObject row, String key, int cfa) {
        JSONArray sites = row.optJSONArray(key);
        if (sites == null) return row.optDouble(key, Double.NaN);
        if (sites.length() != 4) return Double.NaN;
        double sum = 0;
        for (int i = 0; i < 4; i++) {
            double value = sites.optDouble(i, Double.NaN);
            if (value < 0) return Double.NaN;
            sum += channel(i, cfa) == 2 ? value / 2 : value;
        }
        return sum / 3;
    }
}
