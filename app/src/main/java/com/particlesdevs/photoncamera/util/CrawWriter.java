package com.particlesdevs.photoncamera.util;

import android.content.SharedPreferences;
import android.os.ParcelFileDescriptor;

import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.settings.SettingsManager;
import com.particlesdevs.photoncamera.settings.TunablePreferences;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;

/** CinematicRAWStudio container. All instance operations belong to the ordered writer thread. */
public final class CrawWriter implements RawContainerWriter {
    static { System.loadLibrary("craw"); }
    public static final int CODEC_LIVE = 3;
    public static final int CODEC_DENSE = 5;
    public static final int STILL_CODEC = CODEC_LIVE;
    private long handle;
    private final int channels, sampleRate;

    private CrawWriter(long handle, int channels, int sampleRate) {
        this.handle = handle;
        this.channels = channels;
        this.sampleRate = sampleRate;
    }

    public static CrawWriter open(String path, String metadata, int channels, int sampleRate)
            throws IOException {
        int fd = SimpleStorageHelper.openFdForWrite(path);
        // Native code duplicates the write grant. Always close the original.
        try (ParcelFileDescriptor file = fd >= 0 ? ParcelFileDescriptor.adoptFd(fd)
                : ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_TRUNCATE | ParcelFileDescriptor.MODE_WRITE_ONLY)) {
            return open(file, metadata, channels, sampleRate);
        }
    }

    /** Duplicates the descriptor at its current offset; the caller retains ownership. */
    public static CrawWriter open(ParcelFileDescriptor file, String metadata, int channels,
                                  int sampleRate) throws IOException {
        return new CrawWriter(nativeCreate(file.getFd(), metadata), channels, sampleRate);
    }

    /** First frame only. Video passes the small encoded picture from worker to ordered writer. */
    public static final class Preview {
        // CrawPreview.hpp: rotation, white, black[4], neutral[3], matrix[9], matrix mode.
        // Mode 0: XYZ to sensor; 1: Camera2 CCM; 2: sensor to linear sRGB including WB.
        final double[] calibration = new double[19];
        final String[] tunables;
        final float[] tone;
        float[] shading;
        int shadingColumns, shadingRows;
        private final byte[][] encoded = new byte[1][];

        /** DNG XYZ-to-camera matrix, or null for white balance alone. */
        public Preview(int rotation, int white, float[] black, float[] neutral, float[] colorMatrix) {
            calibration[0] = rotation;
            calibration[1] = white;
            copy(black, 2, 4);
            copy(neutral, 6, 3);
            copy(colorMatrix, 9, 9);

            // Snapshot first-frame development settings, not the creative grade.
            String[] pairs = null;
            float[] controls = null;
            try {
                if (PhotonCamera.getAppContext() != null) {
                    controls = snapshotTone(PhotonCamera.getSettings());
                    pairs = snapshotTunables();
                }
            } catch (RuntimeException e) {
                // Unavailable preferences must not abort RAW recording.
                android.util.Log.w("CrawWriter", "Incomplete preview settings; using available defaults", e);
            }
            tunables = pairs;
            tone = controls;
        }

        /** Camera2 R, G-even, G-odd, B gains in stored RAW coordinates, before rotation. */
        Preview withShading(float[] gains, int columns, int rows) {
            if (gains == null || columns < 1 || columns > 64 || rows < 1 || rows > 64
                    || gains.length != columns * rows * 4) return this;
            boolean needed = false;
            for (float v : gains) {
                if (!(v >= 1 && v <= 64)) return this;
                needed |= v != 1;
            }
            if (needed) {
                shading = gains.clone();
                shadingColumns = columns;
                shadingRows = rows;
            }
            return this;
        }

        private static String[] snapshotTunables() {
            SettingsManager manager = PhotonCamera.getSettingsManagerStatic();
            SharedPreferences prefs = manager == null ? null : manager.getDefaultPreferences();
            if (prefs == null) return null;
            // Never change the shared settings or resolve a LUT file for a RAW archive.
            var settings = new LinkedHashMap<>(prefs.getAll());
            settings.remove("pref_tunable_initial_postlut");
            String[] pairs = TunablePreferences.snapshot(settings);
            return pairs.length == 0 ? null : pairs;
        }

        private static float[] snapshotTone(Settings settings) {
            if (settings == null) return null;
            float saturation = (float) settings.saturation;
            float contrast = (float) settings.contrastMpy;
            float shadows = (float) settings.shadows;
            if (!Float.isFinite(saturation) || !Float.isFinite(contrast) || !Float.isFinite(shadows)
                    || (saturation == 1 && contrast == 0 && shadows == 0)) return null;
            // No merged-shot noise estimate is available when embedding the first RAW.
            return new float[]{saturation, contrast, shadows, 0};
        }

        /** Use an already resolved camera-to-linear-sRGB transform without inverting it. */
        static Preview linearSrgb(int rotation, int white, float[] black, float[] neutral, float[] matrix) {
            Preview preview = new Preview(rotation, white, black, neutral, matrix);
            preview.calibration[18] = 1;
            return preview;
        }

        static Preview whiteBalancedSrgb(int rotation, int white, float[] black, float[] neutral, float[] matrix) {
            Preview preview = new Preview(rotation, white, black, neutral, matrix);
            preview.calibration[18] = 2;
            return preview;
        }

        private void copy(float[] values, int offset, int count) {
            if (values == null || values.length != count) return;
            for (float value : values) if (!Float.isFinite(value)) return;
            for (int i = 0; i < count; ++i) calibration[offset + i] = values[i];
        }
    }

    public void writePreview(Preview preview, long timestampNs) throws IOException {
        // The video frame is valid even if the optional thumbnail failed to develop.
        if (preview == null || preview.encoded[0] == null) return;
        nativeWritePreview(requireOpen(), preview.encoded[0], timestampNs);
    }

    /** Direct, tightly packed sensor-domain input, as supplied by the still merge. */
    public void writeRaw16Frame(ByteBuffer raw, int width, int height, int cfa,
                                long timestampNs, String metadata) throws IOException {
        writeRaw16Frame(raw, width, height, cfa, timestampNs, metadata, null);
    }

    public void writeRaw16Frame(ByteBuffer raw, int width, int height, int cfa,
                                long timestampNs, String metadata, Preview preview) throws IOException {
        writeRaw16Frame(raw, width, height, cfa, timestampNs, metadata, preview, 16);
    }

    /** bitDepth is the verified sample width, not an estimate from the sensor white level. */
    public void writeRaw16Frame(ByteBuffer raw, int width, int height, int cfa,
                                long timestampNs, String metadata, Preview preview, int bitDepth) throws IOException {
        ByteBuffer plane = raw.duplicate();
        plane.rewind(); // Preserve the borrowed buffer's position and honor its limit in JNI.
        nativeWriteRaw16Frame(requireOpen(), plane.slice(), width, height, cfa, STILL_CODEC, bitDepth,
                timestampNs, metadata, preview == null ? null : preview.calibration,
                preview == null ? null : preview.tunables, preview == null ? null : preview.tone,
                preview == null ? null : preview.shading, preview == null ? 0 : preview.shadingColumns,
                preview == null ? 0 : preview.shadingRows);
    }

    private static native void nativeWriteRaw16Frame(long handle, ByteBuffer raw, int width,
            int height, int cfa, int codec, int bitDepth, long timestampNs, String metadata,
            double[] calibration, String[] tunables, float[] tone,
            float[] shading, int shadingColumns, int shadingRows) throws IOException;
    private static native void nativeWritePreview(long handle, byte[] picture, long timestampNs) throws IOException;

    public static int encode(ByteBuffer plane, int width, int height, int stride, boolean raw10,
            int cropTop, int cropHeight, boolean bin, int cfa, int codec, ByteBuffer output)
            throws IOException {
        return encode(plane, width, height, stride, raw10, cropTop, cropHeight, bin, cfa, codec, output, null);
    }

    public static int encode(ByteBuffer plane, int width, int height, int stride, boolean raw10,
            int cropTop, int cropHeight, boolean bin, int cfa, int codec, ByteBuffer output,
            Preview preview) throws IOException {
        // slice makes the JNI capacity match the actual camera plane limit.
        plane.rewind();
        return nativeEncode(plane.slice(), width, height, stride, raw10, cropTop, cropHeight,
                bin, cfa, codec, output, preview == null ? null : preview.calibration,
                preview == null ? null : preview.encoded, preview == null ? null : preview.tunables,
                preview == null ? null : preview.tone,
                preview == null ? null : preview.shading, preview == null ? 0 : preview.shadingColumns,
                preview == null ? 0 : preview.shadingRows);
    }

    private long requireOpen() {
        if (handle == 0) throw new IllegalStateException("CRAW writer closed");
        return handle;
    }

    @Override public int writeFrame(ByteBuffer encoded, int length, long timestampNs, String metadata)
            throws IOException {
        nativeWriteFrame(requireOpen(), encoded, length, timestampNs, metadata);
        return length;
    }

    @Override public void writeAudio(short[] samples, long timestampNs) throws IOException {
        nativeWriteAudio(requireOpen(), samples, timestampNs, channels, sampleRate);
    }

    public void writeImu(int sensor, long[] timestamps, float[] xyz) throws IOException {
        nativeWriteImu(requireOpen(), sensor, timestamps, xyz);
    }

    public void writeShading(long timestampNs, int id, int columns, int rows, float[] gains)
            throws IOException {
        nativeWriteShading(requireOpen(), timestampNs, id, columns, rows, gains);
    }

    @Override public long frameCount() { return handle == 0 ? 0 : nativeFrameCount(handle); }

    @Override public void close() throws IOException {
        if (handle == 0) return;
        long closing = handle;
        handle = 0;
        nativeClose(closing);
    }

    private static native long nativeCreate(int fd, String metadata) throws IOException;
    private static native int nativeEncode(ByteBuffer plane, int width, int height, int stride,
            boolean raw10, int cropTop, int cropHeight, boolean bin, int cfa, int codec,
            ByteBuffer output, double[] calibration, byte[][] preview,
            String[] tunables, float[] tone,
            float[] shading, int shadingColumns, int shadingRows) throws IOException;
    private static native void nativeWriteFrame(long handle, ByteBuffer data, int length,
            long timestampNs, String metadata) throws IOException;
    private static native void nativeWriteAudio(long handle, short[] samples, long timestampNs,
            int channels, int rate) throws IOException;
    private static native void nativeWriteImu(long handle, int sensor, long[] timestamps,
            float[] xyz) throws IOException;
    private static native void nativeWriteShading(long handle, long ts, int id, int columns,
            int rows, float[] gains) throws IOException;
    private static native long nativeFrameCount(long handle);
    private static native void nativeClose(long handle) throws IOException;
}
