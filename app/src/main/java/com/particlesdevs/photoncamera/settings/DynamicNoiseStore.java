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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * Multisample persistent store for the dynamic noise model.
 * Keyed by sensor, original RAW dimensions and software-binning mode, then ISO bin (log2 stops).
 * Each active exposure/ISO pair contributes its highest-confidence measurement.
 *
 * Binning is relative to the minimum ISO observed for each profile
 * (any value the device reports, e.g. 50/100/125/200...). The bin index is
 * {@code round(log2(iso / minIso))}. Whenever a new (smaller) minimum ISO is
 * found, the whole binned map for that profile is rebuilt (re-binned)
 * against the new reference so prior samples land in the correct stops.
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
    private static final float MIN_CONFIDENCE = .80f;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    // Single low-priority daemon thread for async disk persistence.
    private static final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DynamicNoiseStore-IO");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        return t;
    });

    // profile -> (isoBin -> IsoBin)
    private final Map<ProfileKey, Map<Integer, IsoBin>> store = new ConcurrentHashMap<>();
    // profile -> ordered raw samples (iso, s, o); source of truth for rebinning
    private final Map<ProfileKey, ArrayList<RawSample>> rawSamples = new ConcurrentHashMap<>();
    // profile -> minimum ISO observed so far (dynamic bin reference)
    private final Map<ProfileKey, Integer> minIso = new ConcurrentHashMap<>();
    // profile -> loaded flag (avoids re-reading disk on every commit)
    private final Set<ProfileKey> loaded = ConcurrentHashMap.newKeySet();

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
        store.clear();
        rawSamples.clear();
        minIso.clear();
        loaded.clear();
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
                        profiles.add(GSON.toJsonTree(dto));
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

        public ProfileKey(int physicalID, int rawWidth, int rawHeight, boolean binned) {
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

    /** One entry per exposure/ISO key in the last ten distinct settings. */
    public static final class IsoBin {
        public static final int MAX_WINDOW = 10;
        private static final int TOP_SAMPLES = 5;
        private final ArrayList<RawSample> samples = new ArrayList<>(MAX_WINDOW);

        private int indexOf(long key) {
            for (int i = 0; i < samples.size(); i++) {
                if (samples.get(i).key == key) return i;
            }
            return -1;
        }

        private void record(RawSample sample) {
            int index = indexOf(sample.key);
            if (index >= 0) {
                if (sample.confidence > samples.get(index).confidence) samples.set(index, sample);
            } else {
                if (samples.size() == MAX_WINDOW) samples.remove(0);
                samples.add(sample);
            }
        }

        private NoiseEstimate averageAt(int targetIso) {
            if (samples.isEmpty()) return null;
            ArrayList<RawSample> ranked = new ArrayList<>(samples);
            ranked.sort((a, b) -> Float.compare(b.confidence, a.confidence));
            float cutoff = ranked.get(Math.min(TOP_SAMPLES, ranked.size()) - 1).confidence;
            double weight = 0, shot = 0, offset = 0;
            for (RawSample sample : ranked) {
                // Include all ties at the boundary, including saturated confidence scores.
                if (sample.confidence < cutoff) break;
                double ratio = (double) targetIso / sample.iso;
                shot += sample.confidence * (sample.s * ratio);
                offset += sample.confidence * (sample.o * ratio * ratio);
                weight += sample.confidence;
            }
            return new NoiseEstimate(shot / weight, offset / weight);
        }

        public int count() {
            return samples.size();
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

    /**
     * Lazily load a physicalID's state from disk on first access. Safe to
     * call repeatedly; only performs I/O once per profile per process.
     */
    private void ensureLoaded(ProfileKey profile) {
        if (!loaded.add(profile)) return;
        File target = fileFor(profile);
        File f = target.exists() ? target : legacyFile(profile.physicalID, profile.binned);
        if (!f.exists()) return;
        try (FileReader r = new FileReader(f)) {
            StoreDto dto = GSON.fromJson(r, StoreDto.class);
            if (dto == null) return;
            if (dto.version == 6 || dto.version == 7) {
                java.nio.file.Files.deleteIfExists(f.toPath());
                return;
            }
            if (!dto.supported() || dto.binned != profile.binned || dto.physicalID != profile.physicalID
                    || (dto.version == CURRENT_VERSION && !f.equals(fileFor(dto)))) {
                Log.d("DynamicNoiseStore", "Discarding store v" + dto.version
                        + " incompatible with v" + CURRENT_VERSION + " pid=" + profile
                        + " (estimator or sampling mode changed)");
                return;
            }
            ArrayList<RawSample> valid = new ArrayList<>();
            int base = Integer.MAX_VALUE;
            if (dto.samples != null) {
                for (RawSample sample : dto.samples) {
                    if (sample != null && validConfidence(sample.confidence)
                            && validSample(sample.iso, sample.s, sample.o)) {
                        valid.add(sample);
                        base = Math.min(base, sample.iso);
                    }
                }
            }
            if (!valid.isEmpty()) {
                if (dto.version == LEGACY_VERSION) {
                    // Claim v8 for one resolution only. A crash after the move leaves a
                    // readable v8 at the new name, so the upgrade can safely resume.
                    if (!f.equals(target)) java.nio.file.Files.move(f.toPath(), target.toPath());
                    dto.setProfile(profile);
                    dto.samples = valid;
                    dto.minIso = base;
                    writeProfile(dto);
                }
                rawSamples.put(profile, valid);
                minIso.put(profile, base);
                rebuildBins(profile, base);
            }
            Log.d("DynamicNoiseStore", "Loaded pid=" + profile
                    + " minIso=" + dto.minIso
                    + " samples=" + (dto.samples == null ? 0 : dto.samples.size()));
        } catch (Exception e) {
            Log.d("DynamicNoiseStore", "Load failed pid=" + profile + ": " + e);
        }
    }

    /**
     * Asynchronously persist a profile's state. Serializes rawSamples
     * and minIso, then writes atomically.
     */
    private void saveAsync(ProfileKey profile) {
        ArrayList<RawSample> samples = rawSamples.get(profile);
        Integer base = minIso.get(profile);
        if (samples == null || base == null) return;
        final StoreDto dto = new StoreDto();
        dto.setProfile(profile);
        dto.minIso = base;
        dto.samples = new ArrayList<>(samples);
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

    /**
     * Log2 ISO bin relative to the current dynamic minimum ISO.
     */
    private static int isoBin(int iso, int baseIso) {
        if (iso <= 0) iso = baseIso;
        if (baseIso <= 0) baseIso = iso;
        double bin = Math.log((double) iso / (double) baseIso) / Math.log(2.0);
        return (int) Math.round(bin);
    }

    /**
     * Rebuild the binned map for a profile from its raw samples against the
     * supplied minimum ISO. Preserves insertion order within each bin so the
     * moving-window average stays temporally consistent.
     */
    private void rebuildBins(ProfileKey profile, int newMinIso) {
        Map<Integer, IsoBin> bins = new ConcurrentHashMap<>();
        ArrayList<RawSample> samples = rawSamples.get(profile);
        if (samples != null) {
            for (RawSample rs : samples) {
                int bin = isoBin(rs.iso, newMinIso);
                IsoBin ib = bins.computeIfAbsent(bin, k -> new IsoBin());
                ib.record(rs);
            }
        }
        store.put(profile, bins);
    }

    /** Record an eligible network prediction and return the estimate for this capture's ISO. */
    public synchronized NoiseEstimate commitAndGet(ProfileKey profile, int iso,
                                      double s, double o, double exposureTime,
                                      float confidence) {
        ensureLoaded(profile);
        // Reject before updating the history or its ISO range.
        if (!validConfidence(confidence) ||
                !validSample(iso, s, o) || !Double.isFinite(exposureTime) || exposureTime <= 0) {
            return resolve(profile, iso);
        }

        RawSample sample = new RawSample(iso, s, o, sceneKey(exposureTime, iso), confidence);
        ArrayList<RawSample> history = rawSamples.computeIfAbsent(profile, k -> new ArrayList<>());
        Integer base = minIso.get(profile);
        if (base == null || iso < base) {
            history.add(sample);
            minIso.put(profile, iso);
            rebuildBins(profile, iso);
        } else {
            IsoBin bin = store.get(profile).computeIfAbsent(isoBin(iso, base), k -> new IsoBin());
            int index = bin.indexOf(sample.key);
            if (index >= 0) {
                RawSample previous = bin.samples.get(index);
                if (confidence <= previous.confidence) return resolve(profile, iso);
                history.set(history.lastIndexOf(previous), sample);
            } else {
                history.add(sample);
            }
            bin.record(sample);
        }
        saveAsync(profile);
        NoiseEstimate applied = resolve(profile, iso);
        Log.d("DynamicNoiseStore", "pid=" + profile + " iso=" + iso + " confidence=" + confidence
                + " measured S=" + s + " O=" + o + " applied S=" + applied.s + " O=" + applied.o);
        return applied;
    }

    public synchronized IsoBin getBin(ProfileKey profile, int iso) {
        ensureLoaded(profile);
        Integer baseIso = minIso.get(profile);
        if (baseIso == null) return null;
        Map<Integer, IsoBin> bins = store.get(profile);
        if (bins == null) return null;
        return bins.get(isoBin(iso, baseIso));
    }

    /** Read the model even when this capture cannot provide a usable fit. */
    public synchronized NoiseEstimate getEstimate(ProfileKey profile, int iso) {
        ensureLoaded(profile);
        return resolve(profile, iso);
    }

    private NoiseEstimate resolve(ProfileKey profile, int iso) {
        if (iso <= 0) return null;
        Integer base = minIso.get(profile);
        Map<Integer, IsoBin> bins = store.get(profile);
        if (base == null || bins == null) return null;
        IsoBin local = bins.get(isoBin(iso, base));
        return local != null ? local.averageAt(iso) : null;
    }

    /** Raw sample kept for re-binning when a new minimum ISO is discovered.
     *  Also serialized to JSON via Gson. */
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
