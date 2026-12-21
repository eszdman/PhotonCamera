package com.particlesdevs.photoncamera.capture;

import com.particlesdevs.photoncamera.control.GyroBurst;
import com.particlesdevs.photoncamera.processing.parameters.IsoExpoSelector.ExpoPair;

import org.junit.Test;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class ZslExposureTest {
    private static GyroBurst frame(long timestamp, int iso, long exposureNs) {
        GyroBurst record = new GyroBurst(0);
        record.frameTimestamp = timestamp;
        record.sensorIso = iso;
        record.exposureTimeNs = exposureNs;
        return record;
    }

    @Test public void matchesSensorIsoByTimestampWithoutCrawOrGyroCoverage() {
        long ts = 9_007_199_254_740_993L;
        GyroBurst anchor = frame(ts, 1265, 40_000_000L);
        assertNull(anchor.captureResult);
        assertFalse(anchor.orientationValid);
        ZslExposure burst = new ZslExposure(Arrays.asList(
                frame(ts + 1, 800, 20_000_000L), anchor.clone()), 9_615_385L, 5248);
        ExpoPair ref = burst.forTimestamp(ts);
        assertEquals(1265, ref.iso);
        assertEquals(40_000_000L, ref.exposure);
        assertEquals(50.6, ref.Exposure(), 1e-12);
        assertEquals(800, burst.forTimestamp(ts + 1).iso);
        assertEquals(16, burst.forTimestamp(ts + 1).Exposure(), 1e-12);
    }

    @Test public void missingResultUsesCompleteLastAePairWithoutSharingLayers() {
        GyroBurst missing = frame(1, 0, 10_000_000L);
        assertFalse(missing.hasSensorExposure());
        ZslExposure burst = new ZslExposure(Collections.singletonList(missing), 40_000_000L, 1265);
        ExpoPair first = burst.forTimestamp(1);
        assertEquals(1265, first.iso);
        assertEquals(40_000_000L, first.exposure);
        first.layerMpy = 2;
        assertEquals(1, burst.forTimestamp(2).layerMpy, 0);
    }

    @Test public void noUsableMetadataDoesNotInventARequest() {
        GyroBurst incomplete = frame(1, 800, 0);
        assertFalse(incomplete.hasSensorExposure());
        assertNull(new ZslExposure(Collections.singletonList(incomplete), null, 800).forTimestamp(1));
        assertNull(new ZslExposure(Collections.emptyList(), 1L, 0).forTimestamp(2));
    }
}
