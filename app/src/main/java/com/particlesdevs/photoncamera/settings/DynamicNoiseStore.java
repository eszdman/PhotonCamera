package com.particlesdevs.photoncamera.settings;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.annotations.SerializedName;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.settings.annotations.TunableAction;
import com.particlesdevs.photoncamera.util.Log;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * Multisample persistent store for the dynamic noise model.
 * Each sensor, original RAW size and software-binning mode shares one bounded
 * chronological history across one-stop ranges. Ranges control eviction only;
 * estimates use nearby measurements without assuming a sensor gain curve.
 *
 * The store persists to JSON in the app's private storage
 * (files/noise_model/&lt;physicalID&gt;_WIDTHxHEIGHT[_binned].json) so learned models survive
 * process restarts. Loading is lazy and saving is async.
 */
public class DynamicNoiseStore {
    private static final String DIR_NAME = "noise_model";
    private static final int LEGACY_VERSION = 8; // Confidence present, but no RAW dimensions.
    private static final int CURRENT_VERSION = 9;
    private static final String PROFILE_FILE = "-?\\d+(?:_\\d+x\\d+)?(?:_binned)?\\.json";
    private static final int CAPACITY = 64;
    private static final int NEIGHBORS = 7;
    private static final double LOCAL_RATIO = Math.pow(2, .75);
    private static final float MIN_CONFIDENCE = .80f;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    // Single low-priority daemon thread for async disk persistence.
    private static final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DynamicNoiseStore-IO");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        return t;
    });

    // Accessed under the store lock. An empty history also caches a missing file.
    private final Map<ProfileKey, History> histories = new HashMap<>();
    private final File storageDirectory;

    public DynamicNoiseStore() {
        this(null);
    }

    // Explicit storage root keeps persistence tests independent of Android.
    DynamicNoiseStore(File storageDirectory) {
        this.storageDirectory = storageDirectory;
    }

    @TunableAction(title = "Reset adaptive noise model", category = "Merge",
            description = "Clear learned noise estimates for all cameras, including binned captures",
            confirmation = "Clear learned noise models for all cameras and resolutions? New photos will rebuild the calibration.",
            successMessage = "Adaptive noise models reset",
            failureMessage = "Could not reset adaptive noise models")
    public static void resetAdaptiveNoiseModel() throws IOException {
        dynamicNoiseStore.resetAll();
    }

    /**
     * Clear every camera and binning mode. Call off the UI thread: serializing
     * deletion after queued saves prevents an older save restoring reset data.
     * The store lock blocks new commits until disk and memory are both reset.
     */
    public synchronized void resetAll() throws IOException {
        runAfterSaves(() -> {
            File[] files = dir().listFiles();
            if (files == null) throw new IOException("Cannot list noise model directory");
            for (File file : files) {
                if (file.getName().matches(PROFILE_FILE + "(?:\\.tmp)?")
                        && !file.delete()) {
                    throw new IOException("Cannot delete noise model " + file.getName());
                }
            }
            return null;
        });
        clearCache();
    }

    private void clearCache() {
        histories.clear();
    }

    // Serialize snapshots, restores and resets with pending writes while commits are locked.
    private static <T> T runAfterSaves(Callable<T> operation) throws IOException {
        Future<T> result = ioExecutor.submit(operation);
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return result.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } catch (ExecutionException e) {
            throw new IOException("Adaptive noise model operation failed", e.getCause());
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    synchronized JsonArray exportProfiles() throws IOException {
        return runAfterSaves(() -> {
            JsonArray profiles = new JsonArray();
            File[] files = dir().listFiles();
            if (files == null) throw new IOException("Cannot list noise model directory");
            for (File file : files) {
                if (!file.getName().matches(PROFILE_FILE)) continue;
                try (FileReader reader = new FileReader(file)) {
                    StoreDto dto = GSON.fromJson(reader, StoreDto.class);
                    if (dto != null && dto.supported() && dto.samples != null
                            && !dto.samples.isEmpty() && file.equals(fileFor(dto))) {
                        dto.compact(0);
                        if (!dto.samples.isEmpty()) profiles.add(GSON.toJsonTree(dto));
                    }
                }
            }
            return profiles;
        });
    }

    synchronized void importProfiles(JsonArray profiles) throws IOException {
        if (profiles.size() == 0) return;
        List<StoreDto> models = new ArrayList<>();
        for (JsonElement profile : profiles) {
            StoreDto dto = GSON.fromJson(profile, StoreDto.class);
            if (dto == null || !dto.supported() || dto.samples == null || dto.samples.isEmpty()
                    || !profile.getAsJsonObject().has("physicalID") || !profile.getAsJsonObject().has("binned")) {
                throw new IOException("Invalid or incompatible adaptive noise model");
            }
            for (RawSample sample : dto.samples) {
                if (sample == null || !validConfidence(sample.confidence) || !validSample(sample.iso, sample.s, sample.o)) {
                    throw new IOException("Invalid adaptive noise sample");
                }
            }
            dto.compact(0);
            models.add(dto);
        }
        try {
            runAfterSaves(() -> {
                for (StoreDto dto : models) writeProfile(dto);
                return null;
            });
        } finally {
            clearCache();
        }
    }

    public static final class ProfileKey {
        final int physicalID;
        final boolean binned;

        final int rawWidth, rawHeight;
        // Calibration hints do not change the file identity or invalidate raw measurements.
        private final int sensorMinIso;

        public ProfileKey(int physicalID, int rawWidth, int rawHeight, boolean binned) {
            this(physicalID, rawWidth, rawHeight, binned, 0);
        }

        public ProfileKey(int physicalID, int rawWidth, int rawHeight, boolean binned,
                          int sensorMinIso) {
            this.sensorMinIso = sensorMinIso;
            if (rawWidth <= 0 || rawHeight <= 0) throw new IllegalArgumentException("Missing RAW dimensions");
            this.rawWidth = rawWidth;
            this.rawHeight = rawHeight;
            this.physicalID = physicalID;
            this.binned = binned;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof ProfileKey)) return false;
            ProfileKey p = (ProfileKey) other;
            return physicalID == p.physicalID && binned == p.binned
                    && rawWidth == p.rawWidth && rawHeight == p.rawHeight;
        }

        @Override public int hashCode() {
            return 31 * (31 * (31 * physicalID + rawWidth) + rawHeight) + (binned ? 1 : 0);
        }

        @Override public String toString() {
            return physicalID + "_" + rawWidth + "x" + rawHeight + (binned ? "_binned" : "");
        }
    }

    public static final class NoiseEstimate {
        public final double s;
        public final double o;

        public NoiseEstimate(double s, double o) {
            this.s = s;
            this.o = o;
        }
    }

    /** A count snapshot for diagnostics; range membership does not restrict lookup. */
    public static final class IsoBin {
        private final int count;
        private IsoBin(int count) { this.count = count; }
        public int count() { return count; }
    }

    private static final class History {
        // The flat order is also the FIFO order of every one-stop sublist.
        final ArrayList<RawSample> samples = new ArrayList<>(CAPACITY + 1);
        int baseIso;

        History(int sensorMinIso) {
            baseIso = sensorMinIso > 0 ? sensorMinIso : 100;
        }

        int range(int iso) {
            // Exact floor(log2(iso/baseIso)), including below the nominal sensor minimum.
            return Math.getExponent((double) iso / baseIso);
        }

        boolean record(RawSample sample) {
            for (int i = 0; i < samples.size(); i++) {
                RawSample prior = samples.get(i);
                if (prior.iso == sample.iso && prior.key == sample.key) {
                    if (prior.confidence >= sample.confidence) return false;
                    // A better fit replaces this vote without refreshing its FIFO age.
                    samples.set(i, sample);
                    return true;
                }
            }
            samples.add(sample);
            if (samples.size() > CAPACITY) {
                // Positive int ratios have binary exponents from -31 through 30.
                int[] counts = new int[62];
                int largest = 0;
                for (RawSample s : samples) largest = Math.max(largest, ++counts[31 + range(s.iso)]);
                // Oldest head wins ties between equally populated ranges.
                for (int i = 0; i < samples.size(); i++) {
                    if (counts[31 + range(samples.get(i).iso)] == largest) {
                        samples.remove(i);
                        break;
                    }
                }
            }
            return true;
        }

        NoiseEstimate resolve(int iso) {
            if (iso <= 0 || samples.isEmpty()) return null;
            // Ranking by the larger/smaller ratio is equivalent to absolute log distance.
            // Visit newest first and insert after ties. Keep only the seven closest.
            double[] distances = new double[NEIGHBORS];
            double[] shot = new double[NEIGHBORS], offset = new double[NEIGHBORS];
            int n = 0;
            for (int i = samples.size() - 1; i >= 0; i--) {
                RawSample sample = samples.get(i);
                double distance = (double) Math.max(iso, sample.iso) / Math.min(iso, sample.iso);
                if (distance > 2) continue;
                int pos = 0;
                while (pos < n && distances[pos] <= distance) pos++;
                if (pos == NEIGHBORS) continue;
                n = Math.min(n + 1, NEIGHBORS);
                for (int j = n - 1; j > pos; j--) {
                    distances[j] = distances[j - 1];
                    shot[j] = shot[j - 1];
                    offset[j] = offset[j - 1];
                }
                double ratio = (double) iso / sample.iso;
                distances[pos] = distance;
                shot[pos] = sample.s * ratio;
                offset[pos] = sample.o * ratio * ratio;
            }
            if (n == 0) return null;
            // If the local window is empty, trust only the nearest within one stop.
            while (n > 1 && distances[n - 1] > LOCAL_RATIO) n--;
            return new NoiseEstimate(logMedian(shot, n), logMedian(offset, n));
        }

        private static double logMedian(double[] values, int n) {
            Arrays.sort(values, 0, n);
            double upper = values[n / 2];
            if ((n & 1) != 0) return upper;
            // Geometric midpoint, also defined for a zero read variance.
            double lower = values[n / 2 - 1];
            return lower == upper ? upper : Math.sqrt(lower) * Math.sqrt(upper);
        }
    }

    private static long sceneKey(double exposureTime, int iso) {
        long expNs = Math.round(exposureTime * 1.0e9);
        return ((long) iso << 32) ^ expNs;
    }

    private static boolean validConfidence(float score) {
        return score >= MIN_CONFIDENCE && score <= 1f;
    }

    private static boolean validSample(int iso, double s, double o) {
        return iso > 0 && Double.isFinite(s) && Double.isFinite(o) && s > 0 && o >= 0;
    }

    private File dir() {
        if (storageDirectory != null) {
            storageDirectory.mkdirs();
            return storageDirectory;
        }
        File base = PhotonCamera.getSettingsManagerStatic().getContext().getFilesDir();
        File d = new File(base, DIR_NAME);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private File fileFor(ProfileKey profile) {
        return new File(dir(), profile + ".json");
    }

    private File legacyFile(int physicalID, boolean binned) {
        return new File(dir(), physicalID + (binned ? "_binned" : "") + ".json");
    }

    private File fileFor(StoreDto dto) {
        return dto.version == LEGACY_VERSION ? legacyFile(dto.physicalID, dto.binned)
                : fileFor(new ProfileKey(dto.physicalID, dto.rawWidth, dto.rawHeight, dto.binned));
    }

    /** Serialized representation of one profile's state. */
    private static final class StoreDto {
        @SerializedName("version")
        int version;
        @SerializedName("physicalID")
        int physicalID;
        @SerializedName("binned")
        boolean binned;
        @SerializedName("rawWidth")
        int rawWidth;
        @SerializedName("rawHeight")
        int rawHeight;
        @SerializedName("minIso")
        int minIso;
        @SerializedName("samples")
        List<RawSample> samples;

        // Replay legacy unbounded histories through the same policy as new captures.
        History compact(int sensorMinIso) {
            History history = new History(sensorMinIso > 0 ? sensorMinIso : minIso);
            for (RawSample sample : samples) {
                if (sample != null && validConfidence(sample.confidence)
                        && validSample(sample.iso, sample.s, sample.o)) history.record(sample);
            }
            minIso = history.baseIso;
            samples = history.samples;
            return history;
        }

        boolean supported() {
            return version == CURRENT_VERSION && rawWidth > 0 && rawHeight > 0
                    || version == LEGACY_VERSION && rawWidth == 0 && rawHeight == 0;
        }

        void setProfile(ProfileKey profile) {
            version = CURRENT_VERSION;
            physicalID = profile.physicalID;
            binned = profile.binned;
            rawWidth = profile.rawWidth;
            rawHeight = profile.rawHeight;
        }
    }

    private History history(ProfileKey profile) {
        History history = histories.computeIfAbsent(profile, this::load);
        // A video-only read may have loaded a profile before camera metadata arrived.
        if (profile.sensorMinIso > 0) history.baseIso = profile.sensorMinIso;
        return history;
    }

    private History load(ProfileKey profile) {
        History history = new History(profile.sensorMinIso);
        File target = fileFor(profile);
        File f = target.exists() ? target : legacyFile(profile.physicalID, profile.binned);
        if (!f.exists()) return history;
        try (FileReader r = new FileReader(f)) {
            StoreDto dto = GSON.fromJson(r, StoreDto.class);
            if (dto == null) return history;
            if (dto.version == 6 || dto.version == 7) {
                java.nio.file.Files.deleteIfExists(f.toPath());
                return history;
            }
            if (!dto.supported() || dto.binned != profile.binned || dto.physicalID != profile.physicalID
                    || (dto.version == CURRENT_VERSION && !f.equals(fileFor(dto))) || dto.samples == null) {
                Log.d("DynamicNoiseStore", "Discarding incompatible store v" + dto.version + " pid=" + profile);
                return history;
            }
            int oldSize = dto.samples.size();
            history = dto.compact(profile.sensorMinIso);
            if (dto.version == LEGACY_VERSION && !history.samples.isEmpty()) {
                // Claim v8 for one resolution only. A crash after the move leaves a
                // readable v8 at the new name, so the upgrade can safely resume.
                if (!f.equals(target)) java.nio.file.Files.move(f.toPath(), target.toPath());
                dto.setProfile(profile);
                writeProfile(dto);
            } else if (dto.version == CURRENT_VERSION && oldSize != history.samples.size()) {
                saveAsync(profile, history);
            }
        } catch (Exception e) {
            Log.d("DynamicNoiseStore", "Load failed pid=" + profile + ": " + e);
        }
        return history;
    }

    private void saveAsync(ProfileKey profile, History history) {
        StoreDto dto = new StoreDto();
        dto.setProfile(profile);
        dto.minIso = history.baseIso;
        dto.samples = new ArrayList<>(history.samples);
        ioExecutor.submit(() -> {
            try {
                writeProfile(dto);
            } catch (IOException e) {
                Log.d("DynamicNoiseStore", "Save failed pid=" + profile + ": " + e);
            }
        });
    }

    private void writeProfile(StoreDto dto) throws IOException {
        File f = fileFor(dto);
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try {
            try (FileWriter w = new FileWriter(tmp)) {
                GSON.toJson(dto, w);
            }
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            tmp.delete();
        }
    }

    /** Record an eligible prediction and return the model for this capture's ISO. */
    public synchronized NoiseEstimate commitAndGet(ProfileKey profile, int iso,
                                      double s, double o, double exposureTime, float confidence) {
        History history = history(profile);
        if (validConfidence(confidence) && validSample(iso, s, o)
                && Double.isFinite(exposureTime) && exposureTime > 0
                && history.record(new RawSample(iso, s, o, sceneKey(exposureTime, iso), confidence))) {
            saveAsync(profile, history);
        }
        return history.resolve(iso);
    }

    public synchronized IsoBin getBin(ProfileKey profile, int iso) {
        if (iso <= 0) return null;
        History history = history(profile);
        int range = history.range(iso), count = 0;
        for (RawSample sample : history.samples) {
            if (history.range(sample.iso) == range) count++;
        }
        return count == 0 ? null : new IsoBin(count);
    }

    /** Evaluate retained ISOs with the live resolver, not a per-range average. */
    public synchronized SortedMap<Integer, NoiseEstimate> snapshot(ProfileKey profile) {
        History history = history(profile);
        SortedMap<Integer, NoiseEstimate> table = new TreeMap<>();
        for (RawSample sample : history.samples) {
            table.computeIfAbsent(sample.iso, history::resolve);
        }
        return table;
    }

    /** Read the model even when this capture cannot provide a usable fit. */
    public synchronized NoiseEstimate getEstimate(ProfileKey profile, int iso) {
        return history(profile).resolve(iso);
    }

    private static final class RawSample {
        @SerializedName("iso")
        final int iso;
        @SerializedName("s")
        final double s;
        @SerializedName("o")
        final double o;
        @SerializedName("key")
        final long key;
        @SerializedName("confidence")
        final float confidence;

        RawSample(int iso, double s, double o, long key, float confidence) {
            this.confidence = confidence;
            this.iso = iso;
            this.s = s;
            this.o = o;
            this.key = key;
        }
    }

    // Process-wide persistent dynamic noise model store.
    public static final DynamicNoiseStore dynamicNoiseStore = new DynamicNoiseStore();
}
