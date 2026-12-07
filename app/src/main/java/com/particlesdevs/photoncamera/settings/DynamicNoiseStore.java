package com.particlesdevs.photoncamera.settings;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/**
 * Multisample persistent store for the dynamic noise model.
 * Keyed by camera/sensor and software-binning mode, then ISO bin (log2 stops).
 * Each active exposure/ISO pair contributes its highest-confidence measurement.
 *
 * Binning is relative to the minimum ISO observed for each physicalID
 * (any value the device reports, e.g. 50/100/125/200...). The bin index is
 * {@code round(log2(iso / minIso))}. Whenever a new (smaller) minimum ISO is
 * found, the whole binned map for that physicalID is rebuilt (re-binned)
 * against the new reference so prior samples land in the correct stops.
 *
 * The store persists to JSON in the app's private storage
 * (files/noise_model/&lt;physicalID&gt;[_binned].json) so learned models survive
 * process restarts. Loading is lazy and saving is async.
 */
public class DynamicNoiseStore {
    private static final String DIR_NAME = "noise_model";
    /** v8 persists network confidence alongside each measured pair. */
    private static final int CURRENT_VERSION = 8;
    private static final float MIN_CONFIDENCE = .80f;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    // Single low-priority daemon thread for async disk persistence.
    private static final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DynamicNoiseStore-IO");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        return t;
    });

    // physicalID -> (isoBin -> IsoBin)
    private final Map<ProfileKey, Map<Integer, IsoBin>> store = new ConcurrentHashMap<>();
    // physicalID -> ordered raw samples (iso, s, o); source of truth for rebinning
    private final Map<ProfileKey, ArrayList<RawSample>> rawSamples = new ConcurrentHashMap<>();
    // physicalID -> minimum ISO observed so far (dynamic bin reference)
    private final Map<ProfileKey, Integer> minIso = new ConcurrentHashMap<>();
    // physicalID -> loaded flag (avoids re-reading disk on every commit)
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
        Future<Void> deletion = ioExecutor.submit(() -> {
            File[] files = dir().listFiles();
            if (files == null) throw new IOException("Cannot list noise model directory");
            for (File file : files) {
                if (file.getName().matches("-?\\d+(?:_binned)?\\.json(?:\\.tmp)?")
                        && !file.delete()) {
                    throw new IOException("Cannot delete noise model " + file.getName());
                }
            }
            return null;
        });
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    deletion.get();
                    break;
                } catch (InterruptedException e) {
                    // Finish the reset before allowing new commits, even if
                    // its initiating UI has gone away. Restore interruption below.
                    interrupted = true;
                }
            }
            store.clear();
            rawSamples.clear();
            minIso.clear();
            loaded.clear();
        } catch (ExecutionException e) {
            throw new IOException("Could not reset adaptive noise models", e.getCause());
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static final class ProfileKey {
        final int physicalID;
        final boolean binned;

        ProfileKey(int physicalID, boolean binned) {
            this.physicalID = physicalID;
            this.binned = binned;
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof ProfileKey)) return false;
            ProfileKey p = (ProfileKey) other;
            return physicalID == p.physicalID && binned == p.binned;
        }

        @Override public int hashCode() {
            return 31 * physicalID + (binned ? 1 : 0);
        }

        @Override public String toString() {
            return physicalID + (binned ? " (binned)" : "");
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
        return new File(dir(), profile.physicalID + (profile.binned ? "_binned" : "") + ".json");
    }

    /** Serialized representation of one physicalID's state. */
    private static final class StoreDto {
        @SerializedName("version")
        int version;
        @SerializedName("physicalID")
        int physicalID;
        @SerializedName("binned")
        boolean binned;
        @SerializedName("minIso")
        int minIso;
        @SerializedName("samples")
        List<RawSample> samples;
    }

    /**
     * Lazily load a physicalID's state from disk on first access. Safe to
     * call repeatedly; only performs I/O once per physicalID per process.
     */
    private void ensureLoaded(ProfileKey profile) {
        if (!loaded.add(profile)) return;
        File f = fileFor(profile);
        if (!f.exists()) return;
        try (FileReader r = new FileReader(f)) {
            StoreDto dto = GSON.fromJson(r, StoreDto.class);
            if (dto == null) return;
            if (dto.version == 6 || dto.version == 7) {
                java.nio.file.Files.deleteIfExists(f.toPath());
                return;
            }
            if (dto.version != CURRENT_VERSION || dto.binned != profile.binned
                    || dto.physicalID != profile.physicalID) {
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
        dto.version = CURRENT_VERSION;
        dto.physicalID = profile.physicalID;
        dto.binned = profile.binned;
        dto.minIso = base;
        dto.samples = new ArrayList<>(samples);
        ioExecutor.submit(() -> {
            File f = fileFor(profile);
            File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
            try {
                try (FileWriter w = new FileWriter(tmp)) {
                    GSON.toJson(dto, w);
                }
                java.nio.file.Files.move(tmp.toPath(), f.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                Log.d("DynamicNoiseStore", "Save failed pid=" + profile + ": " + e);
                tmp.delete();
            }
        });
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
    public synchronized NoiseEstimate commitAndGet(int physicalID, int iso,
                                      double s, double o, double exposureTime, boolean binned,
                                      float confidence) {
        ProfileKey profile = new ProfileKey(physicalID, binned);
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

    public synchronized IsoBin getBin(int physicalID, int iso) {
        ProfileKey profile = new ProfileKey(physicalID, false);
        ensureLoaded(profile);
        Integer baseIso = minIso.get(profile);
        if (baseIso == null) return null;
        Map<Integer, IsoBin> bins = store.get(profile);
        if (bins == null) return null;
        return bins.get(isoBin(iso, baseIso));
    }

    /** Read the model even when this capture cannot provide a usable fit. */
    public synchronized NoiseEstimate getEstimate(int physicalID, int iso, boolean binned) {
        ProfileKey profile = new ProfileKey(physicalID, binned);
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
