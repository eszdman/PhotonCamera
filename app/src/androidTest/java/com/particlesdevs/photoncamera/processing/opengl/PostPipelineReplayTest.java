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
import com.particlesdevs.photoncamera.processing.opengl.postpipeline.PostPipeline;
import com.particlesdevs.photoncamera.processing.render.ColorCorrectionTransform;
import com.particlesdevs.photoncamera.processing.render.NoiseModeler;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.processing.render.SpecificSettingSensor;
import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.processing.opengl.nodes.Node;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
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
        // A separate calibration invocation records the exact sources after all node defines.
        // Subsequent invocations compile only those programs on a 1x1 EGL surface before the first render.
        boolean prepareGl = args.containsKey("postPrepareGl");
        File catalog = new File(InstrumentationRegistry.getInstrumentation().getTargetContext().getFilesDir(),
                "post-replay-gl-programs.json");
        int preparedCompiles = 0;
        if (prepareGl) {
            org.json.JSONArray programs = new org.json.JSONArray(new String(Files.readAllBytes(catalog.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8));
            java.lang.reflect.Method use = GLProg.class.getDeclaredMethod("useShader", String.class, boolean.class);
            use.setAccessible(true);
            try (GLContext gl = new GLContext(1, 1)) {
                for (int i = 0; i < programs.length(); i++) {
                    String key = programs.getString(i);
                    int suffix = key.lastIndexOf('|');
                    use.invoke(gl.mProgram, key.substring(0, suffix), key.endsWith("|compute"));
                }
            }
            assertTrue(programs.length() > 0);
            assertEquals(programs.length(), glBinaries().size());
            preparedCompiles = GLProg.shaderCompilationCount();
        }
        if (args.containsKey("postPrime")) {
            Bundle warmup = new Bundle(args);
            warmup.putString("postTimingOnly", "1");
            render(warmup, false);
        }
        render(args, true);
        if (args.containsKey("postPair")) render(args, true);
        if (prepareGl) {
            assertEquals("GLES compiled during render", preparedCompiles, GLProg.shaderCompilationCount());
            Bundle stats = new Bundle();
            stats.putString("post_gl_prepared_programs", Integer.toString(glBinaries().size()));
            stats.putString("post_gl_render_compiles", Integer.toString(GLProg.shaderCompilationCount() - preparedCompiles));
            InstrumentationRegistry.getInstrumentation().sendStatus(2, stats);
        }
        if (args.containsKey("postRecordGl")) {
            assertTrue(!glBinaries().isEmpty());
            Files.write(catalog.toPath(), new org.json.JSONArray(glBinaries().keySet()).toString()
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, ?> glBinaries() throws ReflectiveOperationException {
        java.lang.reflect.Field field = GLProg.class.getDeclaredField("sBinaryCache");
        field.setAccessible(true);
        return (java.util.Map<String, ?>) field.get(null);
    }

    private void render(Bundle args, boolean reportTiming) throws Exception {
        int w = Integer.parseInt(args.getString("postWidth"));
        int h = Integer.parseInt(args.getString("postHeight"));
        android.content.Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File root = args.containsKey("postPrivateFiles") ? context.getFilesDir() : context.getExternalFilesDir(null);
        boolean nativeCapture = args.containsKey("postNative");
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
        settings.alignAlgorithm = 1;
        settings.cfaPattern = p.cfaPattern;
        settings.noiseRstr = settings.contrastMpy = settings.shadows = 0;
        settings.saturation = 1;
        settings.ultraHdr = args.containsKey("postHdr");
        settings.aspect169 = false;

        String checkpoint = args.getString("postStage");
        boolean profile = args.containsKey("postProfile");
        Bundle timing = new Bundle();
        PostPipeline pipeline = checkpoint == null && !profile ? new PostPipeline() : new PostPipeline() {
            private long nodeStart;
            @Override public void startTimeMeasure() {
                super.startTimeMeasure();
                if (profile) {
                    android.opengl.GLES30.glFinish();
                    nodeStart = SystemClock.elapsedRealtimeNanos();
                }
            }

            @Override protected void postDrawOracle(Node node) {
                super.postDrawOracle(node);
                String name = node.getClass().getSimpleName();
                if (profile) {
                    android.opengl.GLES30.glFinish();
                    timing.putString("post_node_ms_" + name,
                            Double.toString((SystemClock.elapsedRealtimeNanos() - nodeStart) / 1_000_000.0));
                }
                if (!name.equals(checkpoint)) return;
                node.WorkingTexture.BufferLoad();
                ByteBuffer packed = node.WorkingTexture.textureBufferHalfFloat();
                if (packed == null) throw new AssertionError("FP16 readback failed");
                try (FileOutputStream stream = new FileOutputStream(new File(root, "post-stage.rgba16f"))) {
                    while (packed.hasRemaining()) stream.getChannel().write(packed);
                } catch (IOException ex) {
                    throw new AssertionError(ex);
                } finally {
                    Allocator.free(packed);
                }
            }
        };
        if (nativeCapture) {
            pipeline = new PostPipeline() {
                @Override public Bitmap Run(ByteBuffer input, Parameters parameters) {
                    throw new AssertionError("Live capture fell back to GLES");
                }
            };
        }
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
            if (nativeCapture || args.containsKey("postPrepareGl")) {
                long waitStart = SystemClock.elapsedRealtimeNanos();
                assertTrue("Vulkan startup preparation failed", PhotonCamera.awaitVulkanPipelines());
                timing.putString("post_prepare_wait_ms",
                        Double.toString((SystemClock.elapsedRealtimeNanos() - waitStart) / 1_000_000.0));
            }
            long start = SystemClock.elapsedRealtimeNanos();
            Bitmap bitmap = nativeCapture ? pipeline.runCapture(input, p) : pipeline.Run(input, p);
            Bitmap gain = settings.ultraHdr ? pipeline.RunHDRGainMap(p, bitmap, 6).bitmap : null;
            long elapsed = SystemClock.elapsedRealtimeNanos() - start;
            timing.putString("post_total_ms", Double.toString(elapsed / 1_000_000.0));
            if (nativeCapture) {
                timing.putString("post_wall_stages_ms", p.postStages.trim());
                if (!p.postGpuStages.isEmpty()) {
                    timing.putString("post_gpu_stages_ms", p.postGpuStages.trim());
                }
            }
            if (reportTiming) InstrumentationRegistry.getInstrumentation().sendStatus(2, timing);
            try {
                if (!args.containsKey("postTimingOnly")) {
                    ByteBuffer rgba = ByteBuffer.allocate(bitmap.getByteCount());
                    bitmap.copyPixelsToBuffer(rgba);
                    Files.write(new File(root, nativeCapture ? "post-native.rgba8" : "post-gles.rgba8").toPath(), rgba.array());
                    if (gain != null) {
                        rgba.clear();
                        gain.copyPixelsToBuffer(rgba);
                        Files.write(new File(root, nativeCapture ? "post-native-gain.rgba8" : "post-gles-gain.rgba8").toPath(), rgba.array());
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
            if (!pipeline.isStackFrameReleased()) Allocator.free(input);
        }
    }
}
