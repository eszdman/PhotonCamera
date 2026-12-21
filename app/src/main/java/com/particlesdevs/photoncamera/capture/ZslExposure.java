package com.particlesdevs.photoncamera.capture;

import com.particlesdevs.photoncamera.control.GyroBurst;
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

    ExpoPair forTimestamp(long timestamp) {
        GyroBurst record = results.get(timestamp);
        if (record != null) return ExpoPair.captured(record.exposureTimeNs, record.sensorIso);
        // HAL dropped a result. Each frame needs an independent mutable layer multiplier.
        return fallback == null ? null : new ExpoPair(fallback);
    }
}
