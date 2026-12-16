package com.particlesdevs.photoncamera.processing.postpipeline;

import org.json.JSONException;
import org.json.JSONObject;

/** Convert the recording's Camera2 result to the sensor domain used by still replay. */
final class CrawVideoCalibration {
    final int white, shadingId;
    final float[] black, neutral, matrix, display, noise;

    CrawVideoCalibration(JSONObject sensor, JSONObject frame, int cfa) throws JSONException {
        this(sensor, frame, cfa, false);
    }

    CrawVideoCalibration(JSONObject sensor, JSONObject frame, int cfa, boolean binned) throws JSONException {
        int level = frame.optInt("dynamic_white_level", 0);
        if (level <= 0) level = sensor.getInt("white_level");
        if (level <= 0 || level > 65535) throw new JSONException("Invalid video white level");
        black = frame.has("dynamic_black_level") ? CrawColor.values(frame, "dynamic_black_level", 4)
                : CrawColor.values(sensor, "black_level", 4);
        if (black == null) throw new JSONException("Invalid video black level");
        // RAW10 samples are unshifted, even if Camera2 reports RAW_SENSOR levels.
        white = sensor.getInt("bit_depth") == 10 ? Math.min(level, 1023) : level;
        for (int i = 0; i < 4; i++) {
            if (black[i] < 0 || black[i] >= level) throw new JSONException("Invalid video black level");
            black[i] *= (float) white / level;
        }

        CrawColor color = CrawColor.read(sensor, frame);
        neutral = color.neutral();
        matrix = color.matrix();
        display = color.display();

        noise = CrawNoise.camera2(sensor, frame, cfa, binned);
        shadingId = frame.optInt("lshd_ref", 0);
    }
}
