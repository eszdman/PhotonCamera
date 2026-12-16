package com.particlesdevs.photoncamera.util;

import android.graphics.Point;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.util.Size;

import com.particlesdevs.photoncamera.processing.ImageFrame;
import com.particlesdevs.photoncamera.settings.HotPixelStore;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;

/** Capture-only snapshot. CRAW §2.2 stores coordinates, never confidence or learning state. */
public final class CrawDefects {
    private final int width, height, left, top;
    private final boolean binVideo, useCameraMap;
    private final long[] learned;
    private long commonExposure;

    public static CrawDefects still(CameraCharacteristics c, int id, ImageFrame ref, int cfa) {
        // The still profile already describes the exact stored crop and binning kernel.
        long[] map = HotPixelStore.snapshot(id, ref.sourceWidth, ref.sourceHeight, ref.width, ref.height,
                cfa, ref.cropOriginX, ref.cropOriginY, ref.binned);
        return new CrawDefects(ref.width, ref.height, ref.cropOriginX, ref.cropOriginY, false,
                !ref.binned && pixelArrayMatches(c, ref.sourceWidth, ref.sourceHeight), map);
    }

    public static CrawDefects video(CameraCharacteristics c, String cameraId, int sourceWidth, int sourceHeight,
            int width, int height, int top, boolean bin, int cfa) {
        // Video uses a different binning kernel. Project full-resolution sites through CrawRawInput.
        long[] map = new long[0];
        try {
            int id = Integer.parseInt(cameraId.substring(cameraId.indexOf('-') + 1));
            map = HotPixelStore.snapshot(id, sourceWidth, sourceHeight, sourceWidth, sourceHeight, cfa, 0, 0, false);
        } catch (NumberFormatException ignored) { /* No numeric PhotonCamera profile. */ }
        for (int i = 0; i < map.length; i += 3) {
            map[i] = project((int) map[i], bin);
            map[i + 1] = project((int) map[i + 1] - top, bin);
        }
        return new CrawDefects(width, height, 0, top, bin, pixelArrayMatches(c, sourceWidth, sourceHeight), map);
    }

    private static boolean pixelArrayMatches(CameraCharacteristics c, int width, int height) {
        Size size = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        return size != null && size.getWidth() == width && size.getHeight() == height;
    }

    CrawDefects(int width, int height, int left, int top, boolean binVideo, boolean useCameraMap, long[] learned) {
        this.width = width;
        this.height = height;
        this.left = left;
        this.top = top;
        this.binVideo = binVideo;
        this.useCameraMap = useCameraMap;
        this.learned = learned;
    }

    // Each four-sample span becomes two samples, preserving Bayer parity.
    static int project(int coordinate, boolean bin) {
        return bin ? (coordinate >> 2) * 2 + (coordinate & 1) : coordinate;
    }

    public void writeCommon(JSONObject sensor, long shortestNs) throws JSONException {
        write(sensor, shortestNs, null);
        commonExposure = shortestNs;
    }

    public void writeFrame(JSONObject frame, CaptureResult result) throws JSONException {
        Point[] points = useCameraMap && result != null ? result.get(CaptureResult.STATISTICS_HOT_PIXEL_MAP) : null;
        write(frame, frame.optLong("exposure_ns", 0), points);
    }

    private void write(JSONObject target, long exposure, Point[] camera) throws JSONException {
        int count = camera == null ? 0 : camera.length;
        if (count == 0 && (learned.length == 0 || exposure <= commonExposure)) return;
        int[] sites = new int[learned.length / 3 + count];
        int n = 0;
        for (int i = 0; i < learned.length; i += 3) {
            if (learned[i + 2] <= commonExposure || learned[i + 2] > exposure) continue;
            int x = (int) learned[i], y = (int) learned[i + 1];
            if (x >= 0 && y >= 0 && x < width && y < height) sites[n++] = y * width + x;
        }
        for (int i = 0; i < count; i++) {
            int x = project(camera[i].x - left, binVideo), y = project(camera[i].y - top, binVideo);
            if (x >= 0 && y >= 0 && x < width && y < height) sites[n++] = y * width + x;
        }
        if (n == 0) return;
        Arrays.sort(sites, 0, n);
        JSONArray list = new JSONArray();
        for (int i = 0; i < n; i++) {
            if (i == 0 || sites[i] != sites[i - 1])
                list.put(new JSONArray().put(sites[i] % width).put(sites[i] / width));
        }
        target.put("hot_pixels", list);
    }
}
