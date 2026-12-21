package com.particlesdevs.photoncamera.control;

import android.hardware.camera2.CaptureResult;
import androidx.annotation.NonNull;
import com.particlesdevs.photoncamera.util.CrawImuRecorder;

public class GyroBurst {
    public float shakiness;
    public int samples;
    public float[][] movementss;
    public long[] timestampss;
    public float[] integrated;
    /** Camera SENSOR_TIMESTAMP: start of first-row exposure, in nanoseconds. */
    public long frameTimestamp;
    /** Original Camera2 result and shared, immutable IMU window for CRAW export. */
    public CaptureResult captureResult;
    public CrawImuRecorder.Snapshot imu;
    /** Camera2 SENSOR_SENSITIVITY, in sensor units, or zero without a matched result. */
    public int sensorIso;
    public android.util.Pair<Double, Double>[] sensorNoise;
    public long exposureTimeNs;
    public long rollingShutterSkewNs;
    public long orientationTimestamp;
    /** Device-to-world unit quaternion (w,x,y,z), at the exposure midpoint. */
    public double[] orientation = {1, 0, 0, 0};
    public boolean orientationValid;
    /** Different segments must never be compared (sensor stopped or samples were lost). */
    public long orientationSegment;
    /** OIS optical-center displacement at orientationTimestamp, in sensor pixels. */
    public boolean oisValid;
    public float oisX, oisY;
    private final int maxSamples;
    public GyroBurst(int maxSamples){
        this.maxSamples = maxSamples;
        movementss = new float[3][maxSamples];
        timestampss = new long[maxSamples];
        integrated = new float[3];
        samples = 0;
    }

    public boolean hasSensorExposure() {
        return sensorIso > 0 && exposureTimeNs > 0;
    }

    @NonNull
    @Override
    public GyroBurst clone() {
        GyroBurst out = new GyroBurst(maxSamples);
        for (int axis = 0; axis < 3; axis++) out.movementss[axis] = movementss[axis].clone();
        out.timestampss = timestampss.clone();
        out.integrated = integrated.clone();
        out.shakiness = shakiness;
        out.samples = samples;
        out.frameTimestamp = frameTimestamp;
        out.captureResult = captureResult;
        out.imu = imu;
        out.sensorIso = sensorIso;
        out.sensorNoise = sensorNoise;
        out.exposureTimeNs = exposureTimeNs;
        out.rollingShutterSkewNs = rollingShutterSkewNs;
        out.orientationTimestamp = orientationTimestamp;
        out.orientation = orientation.clone();
        out.orientationValid = orientationValid;
        out.orientationSegment = orientationSegment;
        out.oisValid = oisValid;
        out.oisX = oisX;
        out.oisY = oisY;
        return out;
    }
}
