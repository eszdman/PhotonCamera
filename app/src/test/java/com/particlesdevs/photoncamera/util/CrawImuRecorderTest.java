package com.particlesdevs.photoncamera.util;

import android.hardware.SensorManager;
import org.junit.Test;
import java.util.ArrayList;
import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;

public class CrawImuRecorderTest {
    @Test public void snapshotRebasesSeparateSensorsAndClipsToRetainedFrames() throws Exception {
        CrawImuRecorder recorder = new CrawImuRecorder(mock(SensorManager.class));
        recorder.start(null);
        float[] values = {1, 2, 3};
        recorder.record(1, 90, values);
        recorder.record(1, 100, values);
        values[0] = 4;
        recorder.record(2, 101, values);
        recorder.record(1, 104, values);
        recorder.record(2, 108, values);
        CrawImuRecorder.Snapshot snapshot = recorder.snapshot(1000, 1020, 910);
        recorder.record(2, 103, values);
        recorder.stop();
        ArrayList<Integer> sensors = new ArrayList<>();
        snapshot.writeTo((sensor, times, xyz) -> {
            sensors.add(sensor);
            if (sensor == 1) {
                assertArrayEquals(new long[]{0, 4}, times);
                assertArrayEquals(new float[]{1,2,3,4,2,3}, xyz, 0);
            } else {
                assertArrayEquals(new long[]{1}, times);
                assertArrayEquals(new float[]{4,2,3}, xyz, 0);
            }
        }, 1010, 1014);
        assertEquals(java.util.Arrays.asList(1, 2), sensors);
    }
}
