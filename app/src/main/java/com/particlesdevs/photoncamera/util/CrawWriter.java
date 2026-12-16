package com.particlesdevs.photoncamera.util;

import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;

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
        // Layout shared with CrawPreview.hpp: rotation, white, black[4], neutral[3], matrix[9], directSrgb.
        private final double[] calibration = new double[19];
        private final byte[][] encoded = new byte[1][];

        /** DNG XYZ-to-camera matrix, or null for white balance alone. */
        public Preview(int rotation, int white, float[] black, float[] neutral, float[] colorMatrix) {
            calibration[0] = rotation;
            calibration[1] = white;
            copy(black, 2, 4);
            copy(neutral, 6, 3);
            copy(colorMatrix, 9, 9);
        }

        /** Use an already resolved camera-to-linear-sRGB transform without inverting it. */
        static Preview linearSrgb(int rotation, int white, float[] black, float[] neutral, float[] matrix) {
            Preview preview = new Preview(rotation, white, black, neutral, matrix);
            preview.calibration[18] = 1;
            return preview;
        }

        private void copy(float[] values, int offset, int count) {
            if (values == null || values.length != count) return;
            for (float value : values) if (!Float.isFinite(value)) return;
            for (int i = 0; i < count; ++i) calibration[offset + i] = values[i];
        }
    }

    public void writePreview(Preview preview, long timestampNs) throws IOException {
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
                timestampNs, metadata, preview == null ? null : preview.calibration);
    }

    private static native void nativeWriteRaw16Frame(long handle, ByteBuffer raw, int width,
            int height, int cfa, int codec, int bitDepth, long timestampNs, String metadata,
            double[] calibration) throws IOException;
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
                preview == null ? null : preview.encoded);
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
            ByteBuffer output, double[] calibration, byte[][] preview) throws IOException;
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
