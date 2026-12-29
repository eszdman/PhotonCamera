package com.particlesdevs.photoncamera.processing.microPipeline;

import org.junit.Test;

import static org.junit.Assert.*;

public class PreviewStatsTest {
    private static final long MS = 1_000_000L;

    @Test public void tenSecondWorkerWindowsUseMonotonicTimeNotCameraTimestamps() {
        PreviewStats stats = new PreviewStats();
        long window = 10_000 * MS;
        assertFalse(stats.due(window));
        for (int i = 0; i < 20; i++) {
            stats.begin(i * 500 * MS, 1);
            stats.developed((i == 19 ? 180 : 10) * MS);
            stats.fitted(1_400_000L);
        }
        assertFalse(stats.due(window - 1));
        assertTrue(stats.due(window));
        String line = stats.summary(window, 3);
        assertTrue(line, line.contains("10.0s rawFps=4.0 developedFps=2.0 drawFps=0.0 dropped=50.0%"));
        assertTrue(line, line.contains("develop=18.5/10.0/180.0 lut=1.4/1.4/1.4 workers=3"));
        assertTrue(line, line.contains("draws=0 matched=-"));
        assertFalse(stats.due(window));
        stats.begin(window + 50 * MS, 0);
        assertFalse(stats.due(window * 2 - 1));
        assertTrue(stats.due(window * 2));
        line = stats.summary(window * 2, 0);
        assertTrue(line, line.contains("dropped=0.0%"));
        assertTrue(line, line.contains("develop=- lut=- workers=0"));
    }

    @Test public void actualDrawsSeparateLateUploadsFromRepeatedTextures() {
        PreviewStats stats = new PreviewStats();
        stats.begin(0, 0);
        stats.drawn(0, 0);
        stats.drawn(10 * MS, 0);
        stats.drawn(20 * MS, 20 * MS);
        stats.drawn(40 * MS, 30 * MS);
        stats.drawn(50 * MS, 30 * MS);
        String line = stats.summary(10_000 * MS, 2);
        assertTrue(line, line.contains("draws=4 matched=25.0% late=25.0% reused=25.0% noLut=25.0%"));
        assertTrue(line, line.contains("ageMs(avg/max)=10.0/20.0"));
        stats.begin(10_010 * MS, 0);
        stats.developed(137 * MS);
        stats.drawn(60 * MS, 30 * MS);
        line = stats.summary(20_000 * MS, 1);
        assertTrue(line, line.contains("develop=137.0/>100/137.0"));
        assertTrue(line, line.contains("draws=1 matched=0.0% late=0.0% reused=100.0%"));
        assertTrue(line, line.contains("ageMs(avg/max)=30.0/30.0"));
    }
}
