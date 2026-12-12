package com.particlesdevs.photoncamera.util;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;

/** Bounded, streaming IMU capture. No resampling accelerometer data onto gyro timestamps. */
public final class CrawImuRecorder implements SensorEventListener {
    private static final int MAX_SAMPLES = 16384;
    private final SensorManager manager;
    private final ArrayDeque<Sample> samples = new ArrayDeque<>();
    private HandlerThread thread;
    private boolean running;
    private long dropped;

    private static final class Sample {
        final int sensor;
        final long ts;
        final float x, y, z;
        Sample(int sensor, long ts, float[] values) {
            this.sensor = sensor;
            this.ts = ts;
            x = values[0]; y = values[1]; z = values[2];
        }
    }

    public CrawImuRecorder(Context context) {
        this((SensorManager) context.getSystemService(Context.SENSOR_SERVICE));
    }

    public CrawImuRecorder(SensorManager manager) {
        this.manager = manager;
    }

    public void start() {
        thread = new HandlerThread("CRAW-IMU");
        thread.start();
        start(new Handler(thread.getLooper()));
    }

    public void start(Handler handler) {
        synchronized (samples) { samples.clear(); dropped = 0; running = true; }
        for (int type : new int[]{Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ACCELEROMETER}) {
            Sensor sensor = manager.getDefaultSensor(type);
            if (sensor == null || !manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST, handler))
                Log.w("CrawImuRecorder", "Sensor unavailable: " + type);
        }
    }

    @Override public void onSensorChanged(SensorEvent event) {
        record(event.sensor.getType() == Sensor.TYPE_GYROSCOPE ? 1 : 2, event.timestamp, event.values);
    }

    void record(int sensor, long timestamp, float[] values) {
        synchronized (samples) {
            if (!running) return;
            if (samples.size() == MAX_SAMPLES) { samples.removeFirst(); dropped++; }
            samples.addLast(new Sample(sensor, timestamp, values));
        }
    }
    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    public void stop() {
        synchronized (samples) { running = false; }
        manager.unregisterListener(this);
        // Only video owns a thread. Eviction is expected for rolling ZSL history.
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            if (dropped > 0) Log.w("CrawImuRecorder", "IMU samples dropped during storage backlog: " + dropped);
        }
    }

    /** Writer thread only; both camera and sensor timestamps are rebased to the first video frame. */
    public void drain(CrawWriter writer, long cameraOrigin, long sensorToCameraOffset) throws IOException {
        ArrayList<Sample> batch;
        synchronized (samples) { batch = new ArrayList<>(samples); samples.clear(); }
        write(batch, writer::writeImu, cameraOrigin, sensorToCameraOffset, Long.MAX_VALUE);
    }

    /** Freeze the capture window before merge; leave pre-shutter history intact for ZSL. */
    public Snapshot snapshot(long start, long end, long offset) {
        ArrayList<Sample> window = new ArrayList<>();
        synchronized (samples) {
            for (Sample sample : samples) {
                long ts = sample.ts + offset;
                if (ts >= start && ts <= end) window.add(sample);
            }
        }
        return new Snapshot(window, offset);
    }

    public interface Sink {
        void writeImu(int sensor, long[] timestamps, float[] xyz) throws IOException;
    }

    public static final class Snapshot {
        private final ArrayList<Sample> samples;
        public final long offset;

        private Snapshot(ArrayList<Sample> samples, long offset) {
            this.samples = samples;
            this.offset = offset;
        }

        public void writeTo(Sink writer, long origin, long end) throws IOException {
            write(samples, writer, origin, offset, end);
        }
    }

    private static void write(ArrayList<Sample> batch, Sink writer, long cameraOrigin,
                              long sensorToCameraOffset, long end) throws IOException {
        for (int sensor = 1; sensor <= 2; sensor++) {
            int count = 0;
            for (Sample s : batch) if (s.sensor == sensor && s.ts + sensorToCameraOffset >= cameraOrigin
                    && s.ts + sensorToCameraOffset <= end) count++;
            if (count == 0) continue;
            long[] timestamps = new long[count];
            float[] xyz = new float[count * 3];
            int i = 0;
            for (Sample s : batch) {
                long ts = s.ts + sensorToCameraOffset - cameraOrigin;
                if (s.sensor != sensor || ts < 0 || s.ts + sensorToCameraOffset > end) continue;
                timestamps[i] = ts;
                xyz[i * 3] = s.x; xyz[i * 3 + 1] = s.y; xyz[i * 3 + 2] = s.z;
                i++;
            }
            writer.writeImu(sensor, timestamps, xyz);
        }
    }
}
