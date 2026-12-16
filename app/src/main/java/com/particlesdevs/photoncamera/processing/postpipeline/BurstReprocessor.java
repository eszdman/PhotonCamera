package com.particlesdevs.photoncamera.processing.postpipeline;

import android.app.ActivityManager;
import androidx.annotation.Keep;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.api.ExifLensValues;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.processing.ImagePath;
import com.particlesdevs.photoncamera.processing.ProcessingDescription;
import com.particlesdevs.photoncamera.processing.ProcessingXmp;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.settings.TunableSettingsAdapter;
import com.particlesdevs.photoncamera.util.CrawMetadata;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/** Camera-independent replay through native ESD4D alignment/merge and the current post pipeline. */
@Keep
public final class BurstReprocessor {
    private final File input, cacheDir;
    private final boolean craw;
    private final String dateFromName;
    private final byte[] mergedPath; // Borrowed by the synchronous native merge only.
    private final double[] tuning = TunableSettingsAdapter.mergePacket(
            PhotonCamera.getSettingsManagerStatic().getDefaultPreferences().getAll());
    private final float strength;
    private final ProcessingDescription descriptionSettings;
    private int frameCount;
    private long archiveReadNs;
    private String cameraId;
    private Boolean hasGainMap;
    private double focalLength = Double.NaN;
    private long mergeNs;
    private String mergeStages = "", crawInputStages = "";

    String describe(String timings) {
        return descriptionSettings.format(hasGainMap, frameCount, cameraId, focalLength,
                craw ? "CRAW" : "ZIP", timings, null);
    }

    String timingSummary(long postNs) {
        return ProcessingDescription.timingSummary(archiveReadNs + mergeNs + postNs, archiveReadNs, mergeNs, postNs);
    }

    String timingStages() {
        return mergeStages + String.format(Locale.ROOT, "\n ReplayWallMs= readArchive=%.1f", archiveReadNs / 1e6)
                + crawInputStages;
    }

    // Called from native after merge, before writing the pre-tone-map DNG.
    private byte[][] mergedMetadata(int count, long mergeNs, long archiveReadNs, double focalLength,
                                    String wall, String gpu, String alignment, String crawInput) {
        frameCount = count;
        crawInputStages = crawInput;
        this.mergeNs = mergeNs;
        this.archiveReadNs = archiveReadNs;
        if (focalLength > 0) this.focalLength = focalLength;
        mergeStages = "\n VulkanMergeWallMs=" + wall;
        if (!gpu.isEmpty()) mergeStages += "\n VulkanMergeGpuMs=" + gpu;
        if (!alignment.isEmpty()) mergeStages += "\n HalideWorkerOverlapMs=" + alignment;
        if (mergedPath == null) return null;
        String description = "PhotonCamera merged burst\n\n" + describe(timingSummary(0));
        String packet = ProcessingXmp.packet(ProcessingXmp.rdfDescription(timingStages()));
        return new byte[][]{description.getBytes(StandardCharsets.UTF_8), packet.getBytes(StandardCharsets.UTF_8)};
    }

    private BurstReprocessor(File input, File cacheDir, boolean craw, String displayName, File mergedDng,
                             ProcessingDescription descriptionSettings) {
        this.input = input; this.cacheDir = cacheDir; this.craw = craw;
        this.dateFromName = ImagePath.captureDateTime(ImagePath.burstCaptureStem(displayName));
        this.mergedPath = mergedDng == null ? null : path(mergedDng);
        this.descriptionSettings = descriptionSettings;
        this.strength = descriptionSettings.mergeStrength;
    }

    /** Synchronous: call on a worker thread. The caller owns and must close the returned frame. */
    public static NativeFrame render(File input, File cacheDir) throws IOException {
        return render(input, cacheDir, null);
    }

    /** Also write the merged, pre-tone-map Bayer plane to a new caller-owned staging file.
     * Existing files are never replaced. A failed render removes its incomplete output. */
    public static NativeFrame render(File input, File cacheDir, File mergedDng) throws IOException {
        return render(input, cacheDir, mergedDng, null);
    }

    /** Keep the source display name when the input was staged from a content URI. */
    public static NativeFrame render(File input, File cacheDir, String displayName, File mergedDng) throws IOException {
        return replay(input, cacheDir, mergedDng, null, displayName, true);
    }

    /** Write only the merged Bayer plane, without rendering or allocating an output image. */
    public static void mergeToDng(File input, File cacheDir, String displayName, File mergedDng) throws IOException {
        if (mergedDng == null) throw new IOException("Missing merged DNG destination");
        replay(input, cacheDir, mergedDng, null, displayName, false);
    }

    /** Package-private benchmark hook: retains the caller's native stage timings. */
    static NativeFrame render(File input, File cacheDir, File mergedDng, NativePost post) throws IOException {
        return replay(input, cacheDir, mergedDng, post, input == null ? null : input.getName(), true);
    }

    private static NativeFrame replay(File input, File cacheDir, File mergedDng, NativePost post,
                                      String displayName, boolean renderImage) throws IOException {
        if (input == null || !input.isFile() || cacheDir == null || !cacheDir.isDirectory())
            throw new IOException("Missing burst archive or cache directory");
        int magic;
        try (DataInputStream stream = new DataInputStream(new FileInputStream(input))) { magic = stream.readInt(); }
        if (magic != 0x43524157 && magic != 0x504b0304) throw new IOException("Not a CRAW or ZIP burst");
        NativeFrame frame = renderImage ? new NativeFrame() : null;
        boolean success = false, reserved = false;
        try {
            if (mergedDng != null) {
                java.nio.file.Files.createFile(mergedDng.toPath());
                reserved = true;
            }
            NativePost replay = post == null ? new NativePost() : post;
            BurstReprocessor archive = new BurstReprocessor(input, cacheDir, magic == 0x43524157,
                    displayName, mergedDng, replay.replayDescription);
            replay.runArchive(archive, frame);
            success = true;
            return frame;
        } catch (RuntimeException | LinkageError e) {
            throw new IOException("Cannot reprocess burst: " + e.getMessage(), e);
        } finally {
            if (!success) {
                if (frame != null) frame.close();
                if (reserved) java.nio.file.Files.deleteIfExists(mergedDng.toPath());
            }
        }
    }

    // JNI calls back synchronously while the stack-owned native collector is alive.
    private void collect(long handle) throws IOException {
        if (craw) {
            ActivityManager manager = PhotonCamera.getAppContext().getSystemService(ActivityManager.class);
            if (manager == null) throw new IOException("Cannot determine available memory for CRAW replay");
            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            manager.getMemoryInfo(memory);
            // Leave Android's low-memory reserve untouched; these are native buffers.
            readCraw(handle, path(input), Math.max(0L, memory.availMem - memory.threshold));
        } else {
            boolean[] first = {true};
            BurstZipReader.read(input, cacheDir, file -> {
                addDng(handle, path(file));
                if (first[0]) {
                    ParseExif.ExifData exif = ParseExif.fromReprocessedDng(file);
                    String date = exif.DATETIME_ORIGINAL != null ? exif.DATETIME_ORIGINAL : exif.DATETIME;
                    captureMetadata(handle, exif.MAKE, exif.MODEL, date == null ? dateFromName : date,
                            lensForDng(exif.F_NUMBER), lensForDng(exif.FOCAL_LENGTH));
                }
                first[0] = false;
            });
        }
    }
    private static byte[] path(File f) { return f.getAbsolutePath().getBytes(StandardCharsets.UTF_8); }
    private static native void addDng(long handle, byte[] path) throws IOException;
    private native void readCraw(long handle, byte[] path, long availableBytes) throws IOException;

    private static float[] array(JSONObject object, String key, int size) throws JSONException {
        JSONArray source = object.getJSONArray(key);
        if (source.length() != size) throw new JSONException("Invalid " + key);
        float[] values = new float[size];
        for (int i = 0; i < size; i++) {
            values[i] = (float) source.getDouble(i);
            if (!Float.isFinite(values[i])) throw new JSONException("Non-finite " + key);
        }
        return values;
    }
    private static JSONObject json(byte[] data) throws JSONException {
        return new JSONObject(new String(data, StandardCharsets.UTF_8));
    }
    private JSONObject sensor;
    private int cfa, rotation;
    private boolean rawLens;
    private double minExposure = Double.POSITIVE_INFINITY;

    // RawLens has no stored merge order: select its reference by exposure.
    private int readMeta(long handle, byte[] bytes) throws IOException {
        try {
            JSONObject root = json(bytes);
            boolean still = root.has("photon_burst_version");
            JSONObject extra = root.optJSONObject("extraData");
            rawLens = !still && extra != null && CrawMetadata.isRawLensBurst(
                    root.optString("encoder"), extra.optString("recordingType"));
            if (rawLens) {
                sensor = RawLensBurst.sensor(root);
                rotation = RawLensBurst.rotation(root);
                cfa = Arrays.asList("RGGB", "GRBG", "GBRG", "BGGR").indexOf(sensor.getString("cfa"));
                captureMetadata(handle, null, root.optString("uniqueCameraModel",
                        root.optString("UniqueCameraModel", null)), dateFromName, 0, 0);
                return -1;
            }
            JSONObject s = root.getJSONObject("sensor");
            if (root.getInt("photon_burst_version") != 1) throw new IOException("Not a supported still CRAW");
            JSONObject camera = root.optJSONObject("camera"), lens = root.optJSONObject("lens");
            if (camera != null && !camera.isNull("camera_id")) cameraId = camera.optString("camera_id", null);
            String date = root.optString("capture_datetime", "");
            captureMetadata(handle, camera == null ? null : camera.optString("make", null),
                    camera == null ? null : camera.optString("model", null),
                    date.isEmpty() ? dateFromName : date,
                    lensValue(lens, "aperture", "apertures"), lensValue(lens, "focal_length", "focal_lengths"));
            int cfa = Arrays.asList("RGGB", "GRBG", "GBRG", "BGGR").indexOf(s.getString("cfa"));
            int mw = 1, mh = 1;
            float[] gain = {1,1,1,1};
            hasGainMap = s.has("gain_map");
            if (hasGainMap) {
                mw = s.getInt("gain_map_width"); mh = s.getInt("gain_map_height");
                if (mw < 1 || mh < 1 || (long) mw*mh > 65536) throw new IOException("Invalid CRAW gain map");
                gain = array(s, "gain_map", 4*mw*mh);
            }
            // Older bursts put the flat RGB model in the Camera2 per-site field.
            float[] noise = new float[6];
            if (s.has("photon_noise_profile")) noise = array(s, "photon_noise_profile", 6);
            else if (s.has("noise_profile") && s.getJSONArray("noise_profile").optJSONArray(0) == null)
                noise = array(s, "noise_profile", 6);
            calibrate(handle, s.getInt("width"), s.getInt("height"), cfa, s.getInt("white_level"),
                    array(s,"black_level",4), root.getJSONObject("video").getInt("rotation"),
                    array(s,"white_point",3), array(s,"sensor_to_intermediate",9), array(s,"intermediate_to_srgb",9),
                    noise, mw, mh, gain);
            return 0;
        } catch (JSONException e) { throw new IOException("Invalid CRAW calibration: " + e.getMessage(), e); }
    }

    private void calibrateRawLens(long handle, JSONObject frame) throws IOException, JSONException {
        JSONObject s = sensor;
        JSONObject reference = RawLensBurst.reference(frame);
        CrawColor color = CrawColor.read(s, reference);
        int mw = 1, mh = 1;
        float[] gain = {1,1,1,1};
        hasGainMap = !frame.isNull("lensShadingMap");
        if (hasGainMap) {
            mw = frame.getInt("lensShadingMapWidth"); mh = frame.getInt("lensShadingMapHeight");
            gain = RawLensBurst.gains(frame, mw, mh);
        }
        float[] noise = CrawNoise.camera2(s, reference, cfa, false);
        calibrate(handle, s.getInt("width"), s.getInt("height"), cfa, s.getInt("white_level"),
                array(s,"black_level",4), rotation,
                color.neutral(), color.matrix(), color.display(),
                noise, mw, mh, gain);
    }

    private double[] readFrameMeta(long handle, byte[] bytes) throws IOException {
        try {
            JSONObject frame = json(bytes);
            // A late result has no trustworthy exposure. Don't borrow another frame's ISO.
            if (rawLens && !frame.optBoolean("metadataMatched", true)) return null;
            int iso = frame.getInt("iso");
            long ns = frame.optLong(rawLens ? "exposureTime" : "exposure_ns", 0);
            double layer;
            int index;
            if (!rawLens) {
                layer = frame.getDouble("layer_mpy");
                index = frame.optInt("photon_merge_index", -1);
            } else {
                if (iso <= 0 || ns <= 0) throw new IOException("Invalid CRAW exposure");
                layer = (double) ns * iso;
                index = layer < minExposure ? 0 : -1;
                if (index == 0) {
                    // A new lowest exposure replaces the provisional calibration and EXIF anchor.
                    calibrateRawLens(handle, frame);
                    minExposure = layer;
                }
            }
            return new double[]{iso, layer, ns * 1e-9,
                    lensForDng(frame.optString("aperture", null)),
                    lensForDng(frame.optString(rawLens ? "focalLengthMm" : "focal_length", null)), index};
        } catch (JSONException e) { throw new IOException("Invalid CRAW exposure metadata", e); }
    }
    private static double lensValue(JSONObject lens, String selected, String available) {
        if (lens == null) return 0;
        double value = lensForDng(lens.optString(selected, null));
        if (value > 0) return value;
        // Older still archives saved only available values. A fixed lens is unambiguous;
        // never guess which entry was used on cameras with multiple apertures/focal lengths.
        JSONArray values = lens.optJSONArray(available);
        return values != null && values.length() == 1 ? lensForDng(values.optString(0, null)) : 0;
    }
    private static double lensForDng(String value) {
        if (value == null) return 0;
        try {
            String[] parts = value.split("/", -1);
            double number = parts.length == 1 ? Double.parseDouble(parts[0])
                    : parts.length == 2 ? Double.parseDouble(parts[0]) / Double.parseDouble(parts[1]) : 0;
            return ExifLensValues.forTinyDng(number);
        } catch (NumberFormatException ignored) { return 0; }
    }
    private static native void captureMetadata(long handle, String make, String model, String datetime,
            double aperture, double focalLength) throws IOException;
    private static native void calibrate(long handle, int w, int h, int cfa, int white, float[] black, int rotation,
            float[] neutral, float[] sensorMatrix, float[] displayMatrix, float[] noise, int mw, int mh, float[] gain) throws IOException;
}
