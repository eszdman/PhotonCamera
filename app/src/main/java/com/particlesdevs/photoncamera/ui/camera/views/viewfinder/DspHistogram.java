package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import android.opengl.GLES30;

import androidx.annotation.Keep;

import java.nio.ByteBuffer;

/** GL-thread only. Each slot owns a readback and the timestamp of its camera texture. */
final class DspHistogram {
    static final int WIDTH = 320, HEIGHT = 240;
    private static final int BYTES = WIDTH * HEIGHT * 4;
    private final int[] buffers = new int[2];
    private final long[] fences = new long[buffers.length];
    private final long[] timestamps = new long[buffers.length];
    private final int[] counts = new int[PreviewCube.STATS];
    private long uploaded;
    private final ByteBuffer table = ByteBuffer.allocateDirect(PreviewCube.BYTES);
    private final int[] texture = new int[1];
    private int head, pending;
    private long lastTimestamp = Long.MIN_VALUE;

    DspHistogram() {
        System.loadLibrary("galleryHistogram");
        GLES30.glGenBuffers(buffers.length, buffers, 0);
        for (int buffer : buffers) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, buffer);
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, BYTES, null, GLES30.GL_STREAM_READ);
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
    }

    /** Poll without waiting. If both transfers are still busy, skip even the OES draw. */
    boolean beginFrame(long timestamp, PreviewCorrection listener) {
        poll(listener);
        return pending < buffers.length && (timestamp == 0 || timestamp != lastTimestamp);
    }

    void poll(PreviewCorrection listener) {
        while (pending > 0) {
            int status = GLES30.glClientWaitSync(fences[head], 0, 0);
            if (status == GLES30.GL_TIMEOUT_EXPIRED) break;
            GLES30.glDeleteSync(fences[head]);
            fences[head] = 0;
            if (status != GLES30.GL_WAIT_FAILED && readCounts(buffers[head])) {
                listener.onHistogram(timestamps[head], counts);
            }
            head = (head + 1) % buffers.length;
            pending--;
        }
    }

    long uploadedTimestamp() { return uploaded; }

    /** GL thread. The PBO has already been unmapped. Only matched, uncorrected
     * system and post-LLF histograms train the shader; never read the window. */
    int updateLut(long now, PreviewCorrection listener) {
        long matched = listener.copyNewer(uploaded, now, table);
        if (matched > 0) {
            final int n = PreviewCube.EDGE;
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2);
            if (texture[0] == 0) {
                GLES30.glGenTextures(1, texture, 0);
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texture[0]);
                GLES30.glTexStorage3D(GLES30.GL_TEXTURE_3D, 1, GLES30.GL_RGBA8, n, n, n);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE);
            } else {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texture[0]);
            }
            GLES30.glTexSubImage3D(GLES30.GL_TEXTURE_3D, 0, 0, 0, 0, n, n, n,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, table);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            uploaded = matched;
        }
        return uploaded > 0 && now >= uploaded && now - uploaded <= PreviewLut.MAX_AGE_NS ? texture[0] : 0;
    }

    private boolean readCounts(int buffer) {
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, buffer);
        try {
            ByteBuffer pixels = (ByteBuffer) GLES30.glMapBufferRange(
                    GLES30.GL_PIXEL_PACK_BUFFER, 0, BYTES, GLES30.GL_MAP_READ_BIT);
            if (pixels == null) return false;
            boolean valid;
            boolean intact;
            try {
                valid = count(pixels, counts);
            } finally {
                intact = GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER);
            }
            return valid && intact;
        } finally {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        }
    }

    /** The pre-peaking RGBA8 framebuffer is bound. Never copy pixels into the Java heap. */
    void submit(long timestamp) {
        int slot = (head + pending) % buffers.length;
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, buffers[slot]);
        try {
            GLES30.glReadPixels(0, 0, WIDTH, HEIGHT, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0);
            fences[slot] = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            if (fences[slot] == 0) throw new IllegalStateException("DSP readback fence failed");
            timestamps[slot] = lastTimestamp = timestamp;
            pending++;
        } finally {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
        }
    }

    void release() {
        for (long fence : fences) if (fence != 0) GLES30.glDeleteSync(fence);
        GLES30.glDeleteBuffers(buffers.length, buffers, 0);
        GLES30.glDeleteTextures(texture.length, texture, 0);
    }

    // Both callers own a direct 320 x 240 RGBA8 grid and private output bins.
    @Keep static native boolean count(ByteBuffer rgba, int[] counts);
}
