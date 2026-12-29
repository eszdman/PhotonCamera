package com.particlesdevs.photoncamera.capture;

import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.LensShadingMap;
import android.util.Size;

import androidx.annotation.Keep;

import java.nio.ByteBuffer;

/** Camera-thread cache. Never carry calibration across a reader or lens change. */
final class PreviewLensShading {
    private final Rect active;
    private final Size sensor;
    private LensShadingMap cached;
    private float[] factors;
    private ByteBuffer grid;
    private int lastWidth, lastHeight;
    private int[] lastCrop;
    private boolean enabled;

    PreviewLensShading(CameraCharacteristics chars) {
        Rect bounds = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
        active = bounds != null ? bounds : chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
    }

    ByteBuffer grid(CaptureResult result, int width, int height, int[] crop, int cfa) {
        LensShadingMap map = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP);
        // A missing result can occur between valid maps. Reuse the most recent
        // one for this stream, but honor a real all-unity map (already corrected).
        if (map == null) map = cached;
        if (map == null) return null;
        // Frame replaces, never edits, the crop array on a zoom or pan change.
        if (lastCrop == crop && lastWidth == width && lastHeight == height && map.equals(cached)) {
            return enabled ? grid : null;
        }
        int columns = map.getColumnCount(), rows = map.getRowCount();
        if (columns < 1 || columns > 64 || rows < 1 || rows > 64) return null;
        int size = columns * rows * 4;
        if (factors == null || factors.length != size) factors = new float[size];
        map.copyGainFactors(factors, 0);
        enabled = false;
        for (float factor : factors) {
            if (factor == 1f) continue;
            if (grid == null) grid = ByteBuffer.allocateDirect(320 * 240 * 4 * Float.BYTES);
            // Match capture's pre-correction active array, including optical
            // black borders and RAW streams smaller than the sensor pixel array.
            float sx = sensor == null ? 1f : (float) width / sensor.getWidth();
            float sy = sensor == null ? 1f : (float) height / sensor.getHeight();
            enabled = expand(factors, columns, rows, cfa, crop[0], crop[1],
                    crop[0] + crop[2], crop[1] + crop[3],
                    active == null ? 0 : active.left * sx, active == null ? 0 : active.top * sy,
                    active == null ? width - 1 : (active.right - 1) * sx,
                    active == null ? height - 1 : (active.bottom - 1) * sy, grid);
            break;
        }
        cached = map;
        lastWidth = width;
        lastHeight = height;
        lastCrop = crop;
        return enabled ? grid : null;
    }

    @Keep private static native boolean expand(float[] factors, int columns, int rows, int cfa,
            int left, int top, int right, int bottom, float firstX, float firstY,
            float lastX, float lastY, ByteBuffer grid);
}
