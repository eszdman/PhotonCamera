package com.particlesdevs.photoncamera.capture;

import android.hardware.camera2.CaptureResult;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.control.GyroBurst;
import com.particlesdevs.photoncamera.processing.RawBurst;
import com.particlesdevs.photoncamera.util.Log;
import com.particlesdevs.photoncamera.processing.parameters.IsoExpoSelector.ExpoPair;

import java.util.HashMap;

/** Match buffered RAWs to Camera2 results independently of delivery or merge order. */
final class ZslExposure {
    private final HashMap<Long, GyroBurst> results = new HashMap<>();
    private final ExpoPair fallback;

    ZslExposure(Iterable<GyroBurst> records, Long lastExposureNs, Integer lastIso) {
        for (GyroBurst record : records) {
            if (record.hasSensorExposure()) results.put(record.frameTimestamp, record);
        }
        fallback = lastExposureNs != null && lastExposureNs > 0 && lastIso != null && lastIso > 0
                ? ExpoPair.captured(lastExposureNs, lastIso) : null;
    }

    /** Buffered frames have already been exposed; never synthesize a new still request. */
    static void bind(RawBurst burst, CaptureResult result) {
        long[] timestamps = new long[burst.frames.size()];
        for (int i = 0; i < timestamps.length; i++) timestamps[i] = burst.frames.get(i).timestamp;
        PhotonCamera.getGyro().buildZslBurstShakiness(timestamps, burst.motion);
        PhotonCamera.getGyro().CompleteSequence();

        Long exposureNs = result == null ? null : result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = result == null ? null : result.get(CaptureResult.SENSOR_SENSITIVITY);
        ZslExposure measured = new ZslExposure(burst.motion, exposureNs, iso);
        burst.frames.removeIf(frame -> {
            frame.pair = measured.forTimestamp(frame.timestamp);
            if (frame.pair == null) {
                Log.w("ZslExposure", "Dropping ZSL frame without exposure metadata: " + frame.timestamp);
                frame.close();
                return true;
            }
            burst.exposures.put(frame.timestamp, frame.pair.Exposure());
            return false;
        });
    }

    ExpoPair forTimestamp(long timestamp) {
        GyroBurst record = results.get(timestamp);
        if (record != null) return ExpoPair.captured(record.exposureTimeNs, record.sensorIso);
        // HAL dropped a result. Each frame needs an independent mutable layer multiplier.
        return fallback == null ? null : new ExpoPair(fallback);
    }
}
