package com.particlesdevs.photoncamera.processing.postpipeline;

import android.app.ActivityManager;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import com.particlesdevs.photoncamera.settings.DynamicNoiseStore;
import androidx.annotation.Keep;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.api.ExifLensValues;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.processing.ImagePath;
import com.particlesdevs.photoncamera.processing.ProcessingDescription;
import com.particlesdevs.photoncamera.processing.ProcessingXmp;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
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
    /** Called synchronously on the merge thread. Return false to cancel before publication. */
    @FunctionalInterface
    public interface ReplayProgress {
        boolean onProgress(int completed, int total);
    }

    private final File input, cacheDir;
    private final ParcelFileDescriptor crawFd;
    private final ReplayProgress progress;
    private final boolean craw;
    private final String dateFromName;
    private final byte[] mergedPath; // Borrowed by the synchronous native merge only.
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

    private BurstReprocessor(File input, ParcelFileDescriptor crawFd, File cacheDir, boolean craw,
                             String displayName, File mergedDng, ProcessingDescription descriptionSettings,
                             ReplayProgress progress) {
        this.crawFd = crawFd;
        this.progress = progress;
        this.input = input; this.cacheDir = cacheDir; this.craw = craw;
        this.dateFromName = ImagePath.archiveCaptureDateTime(displayName);
        this.mergedPath = mergedDng == null ? null : path(mergedDng);
        this.descriptionSettings = descriptionSettings;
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
        return replay(input, null, cacheDir, displayName, mergedDng, true, null);
    }

    /** Write only the merged Bayer plane, without rendering or allocating an output image. */
    public static void mergeToDng(File input, File cacheDir, String displayName, File mergedDng) throws IOException {
        replay(input, null, cacheDir, displayName, mergedDng, false, null);
    }

    /** Supply exactly one file or borrowed, whole-file seekable CRAW descriptor. The caller keeps
     * the descriptor open through this call and closes the returned frame (null for DNG only). */
    public static NativeFrame replay(File input, ParcelFileDescriptor crawFd, File cacheDir, String displayName,
                                     File mergedDng, boolean renderImage, ReplayProgress progress) throws IOException {
        return replay(input, crawFd, cacheDir, displayName, mergedDng, renderImage, progress, null);
    }

    /** Package-private benchmark hook: retains the caller's native stage timings. */
    static NativeFrame render(File input, File cacheDir, File mergedDng, NativePost post) throws IOException {
        return replay(input, null, cacheDir, input == null ? null : input.getName(), mergedDng, true, null, post);
    }

    private static NativeFrame replay(File input, ParcelFileDescriptor crawFd, File cacheDir, String displayName,
                                      File mergedDng, boolean renderImage, ReplayProgress progress, NativePost post)
            throws IOException {
        if (!renderImage && mergedDng == null) throw new IOException("Missing merged DNG destination");
        if ((input == null) == (crawFd == null) || cacheDir == null || !cacheDir.isDirectory())
            throw new IOException("Expected one burst archive and a cache directory");
        boolean craw = crawFd != null;
        if (input != null) {
            if (!input.isFile()) throw new IOException("Missing burst archive");
            int magic;
            try (DataInputStream stream = new DataInputStream(new FileInputStream(input))) { magic = stream.readInt(); }
            craw = magic == 0x43524157;
            if (!craw && magic != 0x504b0304) throw new IOException("Not a CRAW or ZIP burst");
        }
        NativeFrame frame = renderImage ? new NativeFrame() : null;
        boolean success = false, reserved = false;
        try {
            if (mergedDng != null) {
                java.nio.file.Files.createFile(mergedDng.toPath());
                reserved = true;
            }
            NativePost replay = post == null ? new NativePost() : post;
            BurstReprocessor archive = new BurstReprocessor(input, crawFd, cacheDir, craw,
                    displayName, mergedDng, replay.replayDescription, progress);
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
            readCraw(handle, input == null ? null : path(input), crawFd == null ? -1 : crawFd.getFd(),
                    Math.max(0L, memory.availMem - memory.threshold));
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
    private native void readCraw(long handle, byte[] filename, int fd, long availableBytes) throws IOException;

    private boolean onReplayProgress(int completed, int total) {
        return progress == null || progress.onProgress(completed, total);
    }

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
    private DynamicNoiseStore.ProfileKey noiseKey;
    private JSONObject sensor;
    private int cfa, rotation;
    private boolean frameStream, rawLens, binned;
    private int stillFrames;
    private double minExposure = Double.POSITIVE_INFINITY;

    // 0: stored merge order; -1: RawLens still; positive: exposure-selected stream with LSHD.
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
            // Bursts without a video block can use top-level orientation and the same
            // FRAM calibration and LSHD chunks. Native code validates each frame's codec and depth.
            JSONObject video = root.has("video") ? root.getJSONObject("video") : null;
            if (still ? root.getInt("photon_burst_version") != 1 || video == null
                    : video != null && !CrawMetadata.isVideo(video.optInt("fps_num"), video.optInt("codec")))
                throw new IOException("Not a supported CRAW archive");
            frameStream = !still;
            int depth = frameStream ? s.getInt("bit_depth") : 0;
            if (frameStream && !CrawMetadata.supportsFrameDepth(depth))
                throw new IOException("Invalid CRAW frame depth");
            rotation = video == null ? root.getInt("orientation") : video.getInt("rotation");

            JSONObject camera = root.optJSONObject("camera"), lens = root.optJSONObject("lens");
            if (camera != null && !camera.isNull("camera_id")) cameraId = camera.optString("camera_id", null);
            String date = root.optString("capture_datetime", "");
            captureMetadata(handle, camera == null ? null : camera.optString("make", null),
                    camera == null ? null : camera.optString("model", null),
                    date.isEmpty() ? dateFromName : date,
                    lensValue(lens, "aperture", "apertures"), lensValue(lens, "focal_length", "focal_lengths"));
            sensor = s;
            JSONObject geometry = root.optJSONObject("capture_geometry");
            binned = geometry != null && geometry.optInt("binning", 1) == 2;
            noiseKey = CrawNoise.localProfile(camera, geometry, Build.MANUFACTURER, Build.MODEL);
            cfa = Arrays.asList("RGGB", "GRBG", "GBRG", "BGGR").indexOf(s.getString("cfa"));
            CrawHotPixels.read(handle, s, true);
            return depth;
        } catch (JSONException e) { throw new IOException("Invalid CRAW calibration: " + e.getMessage(), e); }
    }

    // Called only after native has restored still merge order or selected the video anchor.
    private float[] currentNoise(int referenceIso) {
        if (noiseKey == null || referenceIso <= 0) return null;
        DynamicNoiseStore.NoiseEstimate n = DynamicNoiseStore.dynamicNoiseStore.getEstimate(noiseKey, referenceIso);
        return n == null ? null : new float[]{(float) n.s, (float) n.o};
    }

    private void calibrateStill(long handle, JSONObject frame) throws IOException, JSONException {
        JSONObject s = sensor;
        JSONObject reference = rawLens ? RawLensBurst.reference(frame) : frame;
        CrawColor color = CrawColor.read(s, reference);
        int mw = 1, mh = 1;
        float[] gain = {1,1,1,1};
        hasGainMap = rawLens ? !frame.isNull("lensShadingMap") : s.has("gain_map");
        if (hasGainMap && rawLens) {
            mw = frame.getInt("lensShadingMapWidth"); mh = frame.getInt("lensShadingMapHeight");
            gain = RawLensBurst.gains(frame, mw, mh);
        } else if (hasGainMap) {
            mw = s.getInt("gain_map_width"); mh = s.getInt("gain_map_height");
            if (mw < 1 || mh < 1 || (long) mw*mh > 65536) throw new IOException("Invalid CRAW gain map");
            gain = array(s, "gain_map", 4*mw*mh);
        }
        float[] noise = CrawNoise.still(s, reference, cfa, binned);
        calibrate(handle, s.getInt("width"), s.getInt("height"), cfa, s.getInt("white_level"),
                array(s,"black_level",4), rotation,
                color.neutral(), color.matrix(), color.display(),
                noise, mw, mh, gain, 0);
    }

    // The native reader checks geometry as each frame arrives. Do not require the
    // first frame to have WB or a CCM when the actual reference comes later.
    private void setStillGeometry(long handle) throws IOException, JSONException {
        float[] identity = {1,0,0, 0,1,0, 0,0,1};
        calibrate(handle, sensor.getInt("width"), sensor.getInt("height"), cfa, sensor.getInt("white_level"),
                array(sensor, "black_level", 4), rotation, new float[]{1,1,1}, identity, identity,
                new float[6], 1, 1, new float[]{1,1,1,1}, 0);
    }

    private double[] readFrameMeta(long handle, byte[] bytes) throws IOException {
        try {
            JSONObject frame = json(bytes);
            // A late result has no trustworthy exposure. Don't borrow another frame's ISO.
            if ((frameStream || rawLens) && !frame.optBoolean(rawLens ? "metadataMatched" : "metadata_matched", true))
                return null;
            int iso = frame.getInt("iso");
            long ns = frame.optLong(rawLens ? "exposureTime" : "exposure_ns", 0);
            double layer;
            int index;
            if (!frameStream && !rawLens) {
                layer = frame.getDouble("layer_mpy");
                index = frame.optInt("photon_merge_index", -1);
                // Legacy frames without explicit indices are already in merge order.
                if ((index == -1 ? stillFrames : index) == 0) calibrateStill(handle, frame);
                else if (stillFrames == 0) setStillGeometry(handle);
                stillFrames++;
            } else {
                if (iso <= 0 || ns <= 0) throw new IOException("Invalid CRAW exposure");
                layer = (double) ns * iso;
                index = layer < minExposure ? 0 : -1;
                if (index == 0) {
                    // A new lowest exposure replaces the provisional calibration and EXIF anchor.
                    if (rawLens) calibrateStill(handle, frame);
                    else {
                        CrawVideoCalibration cal = new CrawVideoCalibration(sensor, frame, cfa, binned);
                        hasGainMap = cal.shadingId != 0;
                        calibrate(handle, sensor.getInt("width"), sensor.getInt("height"),
                                cfa, cal.white, cal.black, rotation, cal.neutral, cal.matrix,
                                cal.display, cal.noise, 1, 1, new float[]{1,1,1,1}, cal.shadingId);
                    }
                    minExposure = layer;
                }
            }
            CrawHotPixels.read(handle, frame, false);
            return new double[]{iso, layer, ns * 1e-9,
                    lensForDng(frame.optString("aperture", null)),
                    lensForDng(frame.optString(rawLens ? "focalLengthMm" : "focal_length", null)), index};
        } catch (JSONException e) { throw new IOException("Invalid CRAW frame metadata: " + e.getMessage(), e); }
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
            float[] neutral, float[] sensorMatrix, float[] displayMatrix, float[] noise, int mw, int mh, float[] gain,
            int shadingId) throws IOException;
}
