package com.particlesdevs.photoncamera.processing.postpipeline;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.processing.encoder.StillEncoder;
import com.particlesdevs.photoncamera.api.ParseExif;
import androidx.exifinterface.media.ExifInterface;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.settings.SettingsManager;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.FileInputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;
import static org.junit.Assert.*;

/** Optional real-input benchmark. Writes only private cache artifacts; never alters the source. */
@RunWith(AndroidJUnit4.class)
public class PostTextureBenchmark {
    @Test public void reprocessDng() throws Exception {
        String input = InstrumentationRegistry.getArguments().getString("reprocessInput");
        Assume.assumeNotNull(input);
        int runs = Integer.parseInt(InstrumentationRegistry.getArguments().getString("benchmarkRuns", "5"));
        assertTrue("benchmarkRuns must be 1..20", runs >= 1 && runs <= 20);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        androidx.preference.PreferenceManager.setDefaultValues(context, R.xml.preferences, false);
        PreferenceKeys.setDefaults(context);
        // ManagedSwitchPreference defaults are normally persisted by the settings UI.
        // Instrumentation bypasses that UI: explicitly select and report noise reduction.
        boolean oldDenoise = PreferenceKeys.isHdrxNrOn();
        boolean denoise = Boolean.parseBoolean(InstrumentationRegistry.getArguments()
                .getString("benchmarkDenoise", "true"));
        PhotonCamera.getSettingsManagerStatic().set(SettingsManager.SCOPE_GLOBAL,
                PreferenceKeys.Key.KEY_HDRX_NR, denoise);
        Log.i("PostTextureBenchmark", "settings denoise=" + denoise + " hdr=" + PreferenceKeys.isUltraHdrOn());
        File work = Files.createTempDirectory(context.getCacheDir().toPath(), "post-texture-").toFile();
        String name = new File(input).getName().toLowerCase(Locale.ROOT);
        boolean archive = name.endsWith(".craw") || name.endsWith(".zip");
        File staged = new File(work, archive ? (name.endsWith(".craw") ? "input.craw" : "input.zip") : "input.dng");
        File pixels = new File(work, "pixels.rgba");
        try {
            assertTrue("Input must be DNG, CRAW or ZIP", archive || name.endsWith(".dng"));
            // Stage outside every measured iteration; never render or write alongside the source.
            Files.copy(new File(input).toPath(), staged.toPath());
            Log.i("PostTextureBenchmark", "inputType=" + (archive ? "archive" : "dng"));
            // First iteration is explicitly labeled warm-up, not included in the measured series.
            for (int i = -1; i < runs; i++) {
                NativePost post = new NativePost();
                // render() reserves this previously nonexistent path and removes incomplete output.
                File merged = archive ? new File(work, "merged-" + (i + 1) + ".dng") : null;
                long start = SystemClock.elapsedRealtimeNanos();
                try (NativeFrame frame = render(staged, work, merged, post)) {
                    double elapsedMs = (SystemClock.elapsedRealtimeNanos() - start) / 1e6;
                    java.util.Map<String, Double> wall = stages(post.wallStages);
                    assertTrue("Missing native wall stages", !wall.isEmpty());
                    assertTrue("Missing input/metadata stage", wall.containsKey("metadataAndAssets"));
                    double rawInputMs = post.rawInputNs / 1e6;
                    double renderedMs = post.postProcessingNs / 1e6;
                    assertTrue("Missing standalone or archive input timing", rawInputMs > 0);
                    assertTrue("Missing shared post timing", renderedMs > 0);
                    double postStageSumMs = 0;
                    for (double value : wall.values()) postStageSumMs += value;
                    // Input is outside the shared PostProcessingTime and outside its XMP stages.
                    assertEquals("Post time must not include RAW loading", renderedMs, postStageSumMs, 5);
                    double nativeWallMs = rawInputMs + renderedMs;
                    double inputAndMetadataMs = rawInputMs + wall.get("metadataAndAssets");
                    double contextMs = wall.getOrDefault("createContext", 0d);
                    double postWallMs = renderedMs - wall.get("metadataAndAssets") - contextMs;
                    assertTrue("Native wall stages exceed complete render duration", nativeWallMs <= elapsedMs + 5);
                    assertTrue(frame.width() > 0 && frame.height() > 0);
                    frame.writeRgba(pixels.toPath(), false);
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    try (FileInputStream stream = new FileInputStream(pixels)) {
                        byte[] buffer = new byte[65536];
                        for (int n; (n = stream.read(buffer)) != -1;) digest.update(buffer, 0, n);
                    }
                    StringBuilder hash = new StringBuilder();
                    for (byte b : digest.digest()) hash.append(String.format(Locale.ROOT, "%02x", b & 255));
                    Log.i("PostTextureBenchmark", "sample=" + i + " elapsedMs=" + elapsedMs
                            + " size=" + frame.width() + "x" + frame.height() + " sha256=" + hash);
                    Log.i("PostTextureBenchmark", "sample=" + i + " archive=" + archive
                            + " totalIncludingInputMs=" + elapsedMs + " nativeWallMs=" + nativeWallMs
                            + " inputAndMetadataMs=" + inputAndMetadataMs + " createContextMs=" + contextMs
                            + " postWallMs=" + postWallMs + " rawInputMs=" + rawInputMs
                            + " postProcessingMs=" + renderedMs);
                    Log.i("PostTextureBenchmark", "sample=" + i + " wall=" + post.wallStages);
                    Log.i("PostTextureBenchmark", "sample=" + i + " gpu=" + post.gpuStages);
                    String preview = InstrumentationRegistry.getArguments().getString("reprocessPreview");
                    if (i == runs - 1 && preview != null) {
                        File output = new File(context.getCacheDir(), new File(preview).getName());
                        ParseExif.ExifData exif = ParseExif.fromReprocessedDng(archive ? merged : staged);
                        assertTrue(StillEncoder.encodeStill(output.toPath(), frame, exif, false).saved);
                        ExifInterface saved = new ExifInterface(output);
                        String description = new String(saved.getAttributeBytes(ExifInterface.TAG_IMAGE_DESCRIPTION),
                                java.nio.charset.StandardCharsets.UTF_8);
                        assertTrue(description.contains("PostProcessingTime=" + post.postProcessingNs / 1_000_000 + "ms"));
                        if (!archive) assertTrue(description.contains("PrepareRawTime=" + post.rawInputNs / 1_000_000 + "ms"));
                        assertEquals(exif.MAKE, saved.getAttribute(ExifInterface.TAG_MAKE));
                        assertEquals(exif.MODEL, saved.getAttribute(ExifInterface.TAG_MODEL));
                        if (exif.PHOTOGRAPHIC_SENSITIVITY != null)
                            assertEquals(Integer.parseInt(exif.PHOTOGRAPHIC_SENSITIVITY),
                                    saved.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, -1));
                        if (exif.EXPOSURE_TIME != null)
                            assertEquals(Double.parseDouble(exif.EXPOSURE_TIME),
                                    saved.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1), 1e-6);
                    }
                } finally {
                    if (merged != null) Files.deleteIfExists(merged.toPath());
                }
            }
        } finally {
            PhotonCamera.getSettingsManagerStatic().set(SettingsManager.SCOPE_GLOBAL,
                    PreferenceKeys.Key.KEY_HDRX_NR, oldDenoise);
            Files.deleteIfExists(pixels.toPath());
            Files.deleteIfExists(staged.toPath());
            Files.deleteIfExists(work.toPath());
        }
    }

    private static NativeFrame render(File input, File work, File merged, NativePost post) throws Exception {
        if (merged != null) return BurstReprocessor.render(input, work, merged, post);
        NativeFrame frame = new NativeFrame();
        boolean success = false;
        try {
            post.runDng(input, frame);
            success = true;
            return frame;
        } finally {
            if (!success) frame.close();
        }
    }

    private static java.util.Map<String, Double> stages(String summary) {
        java.util.Map<String, Double> values = new java.util.LinkedHashMap<>();
        for (String part : summary.trim().split("\\s+")) {
            if (part.isEmpty()) continue;
            String[] pair = part.split("=", 2);
            assertEquals("Invalid timing entry: " + part, 2, pair.length);
            double value = Double.parseDouble(pair[1]);
            assertTrue("Invalid timing duration: " + part, Double.isFinite(value) && value >= 0);
            assertNull("Duplicate timing stage: " + pair[0], values.put(pair[0], value));
        }
        return values;
    }
}
