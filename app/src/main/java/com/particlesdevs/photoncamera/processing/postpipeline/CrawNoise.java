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
}
