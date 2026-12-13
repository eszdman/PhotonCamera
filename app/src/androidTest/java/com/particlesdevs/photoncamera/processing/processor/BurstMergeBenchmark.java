//
// Created by eszdman on 19.11.2026.
//

package com.particlesdevs.photoncamera.processing.processor;

import static org.junit.Assert.*;

import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.ImageFrame;
import com.particlesdevs.photoncamera.processing.postpipeline.PostPipeline;
import com.particlesdevs.photoncamera.processing.opengl.BurstReplayDiagnostics;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.util.Allocator;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import org.json.JSONObject;

public final class BurstMergeBenchmark {
    public static JSONObject measure(ArrayList<ImageFrame> frames, Parameters p, File rawOutput, File fp16Output,
                                     BurstReplayDiagnostics diagnostics)
        throws Exception {
        PowerManager power =
            (PowerManager) PhotonCamera.getAppContext().getSystemService(Context.POWER_SERVICE);
        JSONObject result = new JSONObject().put("packed_bits", frames.get(0).packedBits);
        if (android.os.Build.VERSION.SDK_INT >= 29)
            result.put("thermal_start", power.getCurrentThermalStatus());
        ByteBuffer output = null;
        KomputeBurst nativeShot = null;
        try {
            long cpu = android.os.Process.getElapsedCpuTime();
            long start = SystemClock.elapsedRealtimeNanos();
            nativeShot = KomputeBurst.merge(frames, p, diagnostics);
            output = nativeShot.bayer;
            result.put("wall_ms", (SystemClock.elapsedRealtimeNanos() - start) / 1e6);
            result.put("process_cpu_ms", android.os.Process.getElapsedCpuTime() - cpu);
            assertEquals(p.rawSize.x * p.rawSize.y * 2, output.capacity());
            result.put("output_sha256", sha256(output));
            if (fp16Output != null) write(fp16Output, output);
            if (rawOutput != null) {
                ByteBuffer raw = Allocator.createU16FromF16(output, p.rawSize.x, p.rawSize.y, 65535, new float[4]);
                assertNotNull(raw);
                try { write(rawOutput, raw); }
                finally { Allocator.free(raw); }
            }
            result.put("merge_stages_ms", p.mergeStages.trim());
            try (PostPipeline post = new PostPipeline()) {
                nativeShot.handOffKernels(post);
                result.put("kernel_sha256", post.kernelParamsBase == null ? JSONObject.NULL : sha256(post.kernelParamsBase));
                diagnostics.finish(post.kernelParamsSize, post.kernelParamsBase);
            }
            if (android.os.Build.VERSION.SDK_INT >= 29)
                result.put("thermal_end", power.getCurrentThermalStatus());
            return result.put("applied_s", p.noiseModeler.baseModel[0].first)
                .put("applied_o", p.noiseModeler.baseModel[0].second)
                .put("backend", "kompute")
                .put("frames", frames.size())
                .put("width", p.rawSize.x)
                .put("height", p.rawSize.y);
        } finally {
            if (output != null)
                Allocator.free(output);
            if (nativeShot != null)
                nativeShot.releaseKernels();
        }
    }

    private static void write(File file, ByteBuffer buffer) throws java.io.IOException {
        ByteBuffer pixels = buffer.duplicate();
        pixels.clear();
        try (FileOutputStream stream = new FileOutputStream(file)) {
            while (pixels.hasRemaining()) stream.getChannel().write(pixels);
        }
        assertEquals(buffer.capacity(), file.length());
    }

    private static String sha256(ByteBuffer buffer) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        ByteBuffer bytes = buffer.duplicate();
        bytes.clear();
        hash.update(bytes);
        StringBuilder hex = new StringBuilder();
        for (byte b : hash.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
        return hex.toString();
    }
}
