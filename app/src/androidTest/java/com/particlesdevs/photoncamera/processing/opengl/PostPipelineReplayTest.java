//
// Created by eszdman on 23.11.2026.
//

package com.particlesdevs.photoncamera.processing.opengl;

import android.graphics.Bitmap;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Pair;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.postpipeline.PostPipeline;
import com.particlesdevs.photoncamera.processing.render.ColorCorrectionTransform;
import com.particlesdevs.photoncamera.processing.render.NoiseModeler;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.processing.render.SpecificSettingSensor;
import com.particlesdevs.photoncamera.util.Allocator;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class PostPipelineReplayTest {
    /** Render the same normalized FP16 Bayer file consumed by post_replay sdr. */
    @Test public void renderMergedBayer() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        Assume.assumeTrue(args.containsKey("postWidth"));
        if (args.containsKey("postPrime")) {
            Bundle warmup = new Bundle(args);
            warmup.putString("postTimingOnly", "1");
            render(warmup, false);
        }
        render(args, true);
        if (args.containsKey("postPair")) render(args, true);
    }

    private void render(Bundle args, boolean reportTiming) throws Exception {
        int w = Integer.parseInt(args.getString("postWidth"));
        int h = Integer.parseInt(args.getString("postHeight"));
        android.content.Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File root = args.containsKey("postPrivateFiles") ? context.getFilesDir() : context.getExternalFilesDir(null);
        String fixture = args.getString("postInput", "post-input.f16");
        byte[] pixels = Files.readAllBytes(new File(root, fixture).toPath());
        assertEquals(w * h * 2, pixels.length);
        Parameters p = new Parameters();
        p.rawSize = new Point(w, h);
        p.sensorPix = new Rect(0, 0, w, h);
        p.mapSize = new Point(1, 1);
        p.gainMap = new float[]{1, 1, 1, 1};
        p.whiteLevel = 1;
        p.whitePoint = new float[]{.51f, 1, .72f};
        p.cfaPattern = 3;
        p.cameraRotation = Integer.parseInt(args.getString("postRotation", "0"));
        p.sensorToProPhoto = new float[]{1,0,0,0,1,0,0,0,1};
        p.CCT = new ColorCorrectionTransform();
        p.CCT.matrix = p.sensorToProPhoto.clone();
        if (args.containsKey("postMatrix")) {
            String[] values = args.getString("postMatrix").split(",");
            assertEquals(9, values.length);
            for (int i = 0; i < 9; i++) p.CCT.matrix[i] = Float.parseFloat(values[i]);
        }
        p.sensorSpecifics = new SpecificSettingSensor();
        Pair<Double,Double> noise = new Pair<>(Double.parseDouble(args.getString("postNoiseS", "0.0001")),
                Double.parseDouble(args.getString("postNoiseO", "0.000001")));
        p.noiseModeler = new NoiseModeler(new Pair[]{noise, noise, noise}, 800, 100, 3, null);
        p.noiseModeler.computeModel = new Pair[]{noise, noise, noise};
        Settings settings = PhotonCamera.getSettings();
        settings.hdrxNR = true;
        settings.cfaPattern = p.cfaPattern;
        settings.noiseRstr = settings.contrastMpy = settings.shadows = 0;
        settings.saturation = 1;
        settings.ultraHdr = args.containsKey("postHdr");
        settings.aspect169 = false;

        Bundle timing = new Bundle();
        PostPipeline pipeline = new PostPipeline();
        if (args.containsKey("postMergeMap")) {
            byte[] bytes = Files.readAllBytes(new File(root, args.getString("postMergeMap")).toPath());
            int mapWidth = Integer.parseInt(args.getString("postMapWidth"));
            int mapHeight = Integer.parseInt(args.getString("postMapHeight"));
            assertEquals(8L * mapWidth * mapHeight, bytes.length);
            ByteBuffer map = ByteBuffer.allocateDirect(bytes.length).order(java.nio.ByteOrder.nativeOrder());
            map.put(bytes).rewind();
            pipeline.kernelParams = map.asShortBuffer();
            pipeline.kernelParamsSize = new Point(mapWidth, mapHeight);
            pipeline.kernelSigma = Float.parseFloat(args.getString("postMapSigma"));
        }
        ByteBuffer input = Allocator.allocate(pixels.length);
        input.put(pixels).rewind();
        android.content.SharedPreferences prefs = PhotonCamera.getSettingsManagerStatic().getDefaultPreferences();
        String key = "pref_tunable_postpipeline_tonepipeline";
        String saved = prefs.getString(key, null);
        String filterKey = "pref_tunable_esd3d2_version";
        String savedFilter = prefs.getString(filterKey, null);
        String selector = "pref_tunable_postpipeline_denoiser";
        String savedSelector = prefs.getString(selector, null);
        String colorScale = "pref_tunable_kerneldenoisev3_colorscale";
        boolean hadScale = prefs.contains(colorScale);
        int previousScale = prefs.getInt(colorScale, 0);
        String sharpnessKey = "pref_sharpness_seekbar_key";
        String previousSharpness = prefs.getString(sharpnessKey, null);
        try {
            android.content.SharedPreferences.Editor overrides = prefs.edit().putString(key, args.getString("postTone", "curve"));
            if (args.containsKey("postDenoiseVersion")) overrides.putString(filterKey, args.getString("postDenoiseVersion"));
            if (args.containsKey("postDenoiser")) overrides.putString(selector, args.getString("postDenoiser"));
            if (args.containsKey("postColorScale"))
                overrides.putInt(colorScale, Integer.parseInt(args.getString("postColorScale")));
            if (args.containsKey("postSharpness")) overrides.putString(sharpnessKey, args.getString("postSharpness"));
            overrides.apply();
            long waitStart = SystemClock.elapsedRealtimeNanos();
            assertTrue("Vulkan startup preparation failed", PhotonCamera.awaitVulkanPipelines());
            timing.putString("post_prepare_wait_ms",
                    Double.toString((SystemClock.elapsedRealtimeNanos() - waitStart) / 1_000_000.0));
            long start = SystemClock.elapsedRealtimeNanos();
            PostPipeline.Result rendered = pipeline.runCapture(input, p, null);
            Bitmap bitmap = rendered.base;
            Bitmap gain = rendered.gainMap;
            assertEquals(settings.ultraHdr, gain != null);
            long elapsed = SystemClock.elapsedRealtimeNanos() - start;
            timing.putString("post_total_ms", Double.toString(elapsed / 1_000_000.0));
            timing.putString("post_wall_stages_ms", p.postStages.trim());
            if (!p.postGpuStages.isEmpty()) timing.putString("post_gpu_stages_ms", p.postGpuStages.trim());
            if (reportTiming) InstrumentationRegistry.getInstrumentation().sendStatus(2, timing);
            try {
                if (!args.containsKey("postTimingOnly")) {
                    ByteBuffer rgba = ByteBuffer.allocate(bitmap.getByteCount());
                    bitmap.copyPixelsToBuffer(rgba);
                    Files.write(new File(root, "post-native.rgba8").toPath(), rgba.array());
                    if (gain != null) {
                        rgba.clear();
                        gain.copyPixelsToBuffer(rgba);
                        Files.write(new File(root, "post-native-gain.rgba8").toPath(), rgba.array());
                    }
                }
            } finally {
                if (gain != null) gain.recycle();
                bitmap.recycle();
            }
        } finally {
            android.content.SharedPreferences.Editor restore = prefs.edit().putString(key, saved);
            if (args.containsKey("postDenoiseVersion")) restore.putString(filterKey, savedFilter);
            if (args.containsKey("postDenoiser")) restore.putString(selector, savedSelector);
            if (args.containsKey("postColorScale")) {
                if (hadScale) restore.putInt(colorScale, previousScale);
                else restore.remove(colorScale);
            }
            if (args.containsKey("postSharpness")) restore.putString(sharpnessKey, previousSharpness);
            restore.commit();
            Allocator.free(input);
            pipeline.close();
        }
    }
}
