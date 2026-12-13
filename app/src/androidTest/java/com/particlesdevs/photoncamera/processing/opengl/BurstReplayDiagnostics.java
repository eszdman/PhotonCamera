package com.particlesdevs.photoncamera.processing.opengl;

import android.graphics.Point;
import android.os.Bundle;
import android.util.Half;
import androidx.annotation.Keep;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import static org.junit.Assert.*;

/** Copies optional debug exports while the native ESD4D frame owns its buffers. */
@Keep
public final class BurstReplayDiagnostics {
    final boolean observeMotion, observeMerge;
    final float alignmentNoiseScale;
    JSONObject hotPixels;

    private final Point raw;
    private final int frameCount, tilesX, packedWidth;
    private final String variant, overrideName;
    private final File output, mergeDir, atlasDir;
    private final boolean dumpFlow, dumpAtlas;
    private final JSONArray regions, records = new JSONArray();
    private ByteBuffer atlas, override;
    private JSONObject atlasMetadata;

    BurstReplayDiagnostics(Bundle args, File input, File output, String name, String variant,
                           Point raw, int cfa, int frameCount) throws Exception {
        this.output = output;
        this.raw = raw;
        this.frameCount = frameCount;
        this.variant = variant;
        tilesX = raw.x / 800 + 1;
        packedWidth = raw.x / 2 + (cfa == 1 ? 1 : 0);
        alignmentNoiseScale = Float.parseFloat(args.getString("alignmentNoiseScale", "1"));
        overrideName = args.getString("alignmentOverride", "none");
        dumpAtlas = Boolean.parseBoolean(args.getString("dumpAtlas", "false")) || args.containsKey("alignmentOverride");
        dumpFlow = Boolean.parseBoolean(args.getString("dumpAlignment", "false"))
                || Boolean.parseBoolean(args.getString("onlyAlignment", "false"));
        observeMotion = dumpAtlas || dumpFlow;
        observeMerge = Boolean.parseBoolean(args.getString("dumpMerge", "false"));
        mergeDir = new File(output, name + "-merge");
        atlasDir = new File(output, name + "-alignment");
        regions = new JSONArray(args.getString("dumpMergeRegions", "[[1920,704,128,224],[720,144,192,112],[1376,1024,160,160]]"));
        if (observeMerge) Files.createDirectories(mergeDir.toPath());
        if (dumpAtlas) Files.createDirectories(atlasDir.toPath());
        if (args.containsKey("alignmentOverride")) {
            File file = new File(input, overrideName);
            assertEquals(input.getCanonicalFile(), file.getCanonicalFile().getParentFile());
            override = ByteBuffer.wrap(Files.readAllBytes(file.toPath())).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private void motion(int frame, int tile, int w, int h, ByteBuffer bytes) throws Exception {
        FloatBuffer field = bytes.order(ByteOrder.nativeOrder()).asFloatBuffer();
        // Raw/2 displacement in planar x,y order for the standalone flow export.
        if (dumpFlow) {
            ByteBuffer data = ByteBuffer.allocate(w*h*8).order(ByteOrder.LITTLE_ENDIAN);
            for (int c = 0; c < 2; ++c) {
                int halfSize = (c == 0 ? raw.x : raw.y) / 2;
                for (int i = 0; i < w*h; ++i)
                    data.putFloat(field.get(4*i+c)*halfSize + field.get(4*i+c+2));
            }
            String file = String.format(Locale.ROOT, "%s-flow-f%02d.f32", variant, frame);
            Files.write(new File(output, file).toPath(), data.array());
        }
        if (!dumpAtlas) return;
        int gw = raw.x/tile + 1, gh = raw.y/tile + 1;
        int aw = tilesX * gw, ah = ((frameCount-1)/tilesX + 1) * gh;
        if (atlas == null) {
            atlas = ByteBuffer.allocate(Math.multiplyExact(Math.multiplyExact(aw, ah), 16)).order(ByteOrder.LITTLE_ENDIAN);
            if (override != null) assertEquals(atlas.capacity(), override.capacity());
            atlasMetadata = new JSONObject().put("atlas_size", new JSONArray(new int[]{aw,ah}))
                    .put("frame_grid", new JSONArray(new int[]{gw,gh})).put("tile_raw", tile)
                    .put("tiles_x", tilesX).put("override", overrideName);
        }
        int ox = ((frame-1)%tilesX)*gw, oy = ((frame-1)/tilesX)*gh;
        FloatBuffer original = atlas.asFloatBuffer();
        for (int y = 0; y < gh; ++y) {
            for (int x = 0; x < gw; ++x) {
                int from = 4 * (Math.min(y,h-1)*w + Math.min(x,w-1));
                int to = 4 * ((oy+y)*aw + ox+x);
                for (int c = 0; c < 4; ++c) original.put(to+c, field.get(from+c));
            }
        }
        if (override != null) {
            FloatBuffer replacement = override.asFloatBuffer();
            for (int y = 0; y < h; ++y)
                for (int x = 0; x < w; ++x)
                    for (int c = 0; c < 4; ++c)
                        field.put(4*(y*w+x)+c, replacement.get(4*((oy+y)*aw+ox+x)+c));
        }
    }

    private void merged(int frame, float weight, float noiseS, float noiseO,
                        ByteBuffer base, ByteBuffer candidate, ByteBuffer merged) throws Exception {
        for (int i = 0; i < regions.length(); ++i) {
            JSONArray box = regions.getJSONArray(i);
            String prefix = String.format(Locale.ROOT, "f%02d-r%d-", frame, i);
            writeRegion(prefix+"base", base, packedWidth, box);
            writeRegion(prefix+"candidate", candidate, packedWidth, box);
            writeRegion(prefix+"merged", merged, packedWidth, box);
        }
        records.put(new JSONObject().put("frame", frame).put("weight", weight)
                .put("noise_s", noiseS).put("noise_o", noiseO).put("regions", regions));
    }

    private void writeRegion(String name, ByteBuffer buffer, int pitch, JSONArray box) throws Exception {
        int x = box.getInt(0), y = box.getInt(1), w = box.getInt(2), h = box.getInt(3);
        ShortBuffer pixels = buffer.order(ByteOrder.nativeOrder()).asShortBuffer();
        assertTrue("ROI outside packed Bayer plane", x >= 0 && y >= 0 && w > 0 && h > 0 &&
                (long)x+w <= pitch && (long)y+h <= pixels.capacity()/4/pitch);
        ByteBuffer data = ByteBuffer.allocate(Math.multiplyExact(Math.multiplyExact(w,h),16)).order(ByteOrder.LITTLE_ENDIAN);
        for (int row = y; row < y+h; ++row) {
            pixels.position((row*pitch+x)*4);
            for (int i = 0; i < 4*w; ++i) data.putFloat(Half.toFloat(pixels.get()));
        }
        Files.write(new File(mergeDir, name+".f32").toPath(), data.array());
    }

    private void hotPixels(int[] sites, int candidates, boolean rejectedOverfull, int[] correctedPerFrame) throws Exception {
        JSONArray xy = new JSONArray();
        for (int site : sites) xy.put(new JSONArray(new int[]{site%raw.x, site/raw.x}));
        hotPixels = new JSONObject().put("raw_xy", xy).put("candidates", candidates)
                .put("rejected_overfull", rejectedOverfull).put("corrected_per_frame", new JSONArray(correctedPerFrame));
    }

    public void finish(Point kernelSize, ByteBuffer kernels) throws Exception {
        if (atlas != null) {
            Files.write(new File(atlasDir, "original.f32").toPath(), atlas.array());
            if (override != null) Files.write(new File(atlasDir, "used.f32").toPath(), override.array());
            json(atlasDir, "metadata", atlasMetadata);
        }
        if (observeMerge) {
            if (kernels == null) {
                assertNull(kernelSize);
                Files.deleteIfExists(new File(mergeDir, "kernels.f32").toPath());
                json(mergeDir, "kernel-size", new JSONArray(new int[]{0, 0}));
            } else {
                assertNotNull(kernelSize);
                writeRegion("kernels", kernels, kernelSize.x, new JSONArray(new int[]{0,0,kernelSize.x,kernelSize.y}));
                json(mergeDir, "kernel-size", new JSONArray(new int[]{kernelSize.x,kernelSize.y}));
            }
            json(mergeDir, "records", records);
        }
    }

    private static void json(File dir, String name, Object value) throws Exception {
        Files.write(new File(dir, name+".json").toPath(), value.toString().getBytes(StandardCharsets.UTF_8));
    }
}
