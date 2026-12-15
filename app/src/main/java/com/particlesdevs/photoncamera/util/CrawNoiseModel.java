package com.particlesdevs.photoncamera.util;

import com.particlesdevs.photoncamera.settings.DynamicNoiseStore;
import com.particlesdevs.photoncamera.settings.DynamicNoiseStore.ProfileKey;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** CRAW §2.1: one normalized, ISO-dependent model for the entire take. */
public final class CrawNoiseModel {
    private CrawNoiseModel() {}

    public static void writeStill(JSONObject sensor, DynamicNoiseStore store, ProfileKey profile)
            throws JSONException {
        // The still model was learned after any software binning.
        write(sensor, store, profile, 1.0);
    }

    public static void writeVideo(JSONObject sensor, DynamicNoiseStore store, String cameraId,
            int sourceWidth, int sourceHeight, boolean bin) throws JSONException {
        writeVideo(sensor, store, cameraId, sourceWidth, sourceHeight, bin, 0);
    }

    public static void writeVideo(JSONObject sensor, DynamicNoiseStore store, String cameraId,
            int sourceWidth, int sourceHeight, boolean bin, int sensorMinIso) throws JSONException {
        int id;
        try {
            id = Integer.parseInt(cameraId.substring(cameraId.indexOf('-') + 1));
        } catch (NumberFormatException ignored) {
            return; // No numeric physical camera profile.
        }
        // CrawRawInput averages four same-phase samples, unlike the still binning kernel.
        write(sensor, store, new ProfileKey(id, sourceWidth, sourceHeight, false, sensorMinIso),
                bin ? 0.25 : 1.0);
    }

    private static void write(JSONObject sensor, DynamicNoiseStore store, ProfileKey profile,
            double varianceScale) throws JSONException {
        JSONArray entries = new JSONArray();
        for (var entry : store.snapshot(profile).entrySet()) {
            var model = entry.getValue();
            if (!Double.isFinite(model.s) || !Double.isFinite(model.o)) continue;
            // One scalar per coefficient applies to all four Bayer cells.
            entries.put(new JSONObject().put("iso", entry.getKey())
                    .put("gain", model.s * varianceScale).put("read_var", model.o * varianceScale));
        }
        if (entries.length() > 0) {
            sensor.put("noise_model", new JSONObject().put("type", "iso_table")
                    .put("units", "normalized").put("source", "estimated").put("entries", entries));
        }
    }
}
