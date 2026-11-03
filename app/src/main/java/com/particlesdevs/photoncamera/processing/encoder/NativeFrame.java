package com.particlesdevs.photoncamera.processing.encoder;

import android.os.Build;
import android.os.ParcelFileDescriptor;
import androidx.annotation.Keep;

import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.processing.ImageSaver;
import com.particlesdevs.photoncamera.processing.ProcessingXmp;
import com.particlesdevs.photoncamera.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

/** Owns a completed Vulkan readback through synchronous encoding and file output. */
@Keep
public final class NativeFrame implements AutoCloseable {
    private static final String TAG = "NativeFrame";
    private long handle;
    private int width, height;
    private int gainWidth, gainHeight;
    private String replayDescription, replayStages;
    private boolean tenBit;

    /** Attach facts about this render, not the processing timings of the source DNG. */
    public void setReplayProcessing(String description, String stages) {
        replayDescription = description;
        replayStages = stages;
    }

    void applyReplayProcessing(ParseExif.ExifData exif) {
        if (exif != null && replayDescription != null) exif.setReplayProcessing(replayDescription, replayStages);
    }

    private synchronized void adopt(long frame, int w, int h, int gw, int gh, boolean tenBit) {
        if (handle != 0) throw new IllegalStateException("Capture already owns a rendered frame");
        width = w;
        height = h;
        gainWidth = gw;
        gainHeight = gh;
        this.tenBit = tenBit;
        handle = frame;
    }

    public int width() { return width; }
    public int height() { return height; }
    public boolean hasGainMap() { return gainWidth > 0 && gainHeight > 0; }
    public boolean isTenBit() { return tenBit; }

    private void requireOpen() {
        if (handle == 0) throw new IllegalStateException("Missing capture frame");
    }

    synchronized void saveJpeg(Path dest, ParseExif.ExifData exif, boolean hdr) throws IOException {
        requireOpen();
        int quality = hdr ? 95 : ImageSaver.JPG_QUALITY;
        byte[] app1 = null;
        if (exif != null) {
            exif.setRenderedSize(width, height);
            app1 = ParseExif.buildApp1Segment(exif);
            if (hdr && app1 == null) throw new IOException("Cannot build Ultra HDR EXIF");
            if (!hdr && app1 != null && !exif.timingRdf.isEmpty()) {
                byte[] xmp = ProcessingXmp.app1(ProcessingXmp.packet(exif.timingRdf).getBytes(StandardCharsets.UTF_8));
                app1 = ByteBuffer.allocate(app1.length + xmp.length).put(app1).put(xmp).array();
            }
        }
        try (ParcelFileDescriptor out = openOutput(dest)) {
            if (hdr) writeHdr(handle, out.getFd(), quality, app1, exif == null ? "" : exif.timingRdf);
            else writeBase(handle, out.getFd(), quality, app1);
        }
        if (exif != null && app1 == null)
            ImageSaver.Util.writeJpegExif(dest, exif);
    }

    synchronized void saveHeic(Path dest, ParseExif.ExifData exif, boolean hdr) throws Exception {
        saveHeic(dest, exif, hdr, false, tenBit);
    }

    synchronized void saveHeic(Path dest, ParseExif.ExifData exif, boolean hdr,
            boolean displayP3) throws Exception {
        saveHeic(dest, exif, hdr, displayP3, tenBit);
    }

    synchronized void saveHeic(Path dest, ParseExif.ExifData exif, boolean hdr,
            boolean displayP3, boolean tenBit) throws Exception {
        requireOpen();
        if (exif != null) exif.setRenderedSize(width, height);
        ByteBuffer raw = pixels(handle, false);
        ByteBuffer eightBit = this.tenBit ? pixels8(handle) : raw;
        ByteBuffer base = tenBit ? raw : eightBit;
        if (hdr) {
            // The QTI 10-bit still encoder pads its input to a 512 grid and
            // adds a clap. Some Android HEIF gain-map readers then report the
            // file as Ultra HDR but never apply the boost. Keep a Main10 base
            // only for exact-grid sizes on platform releases with the HEIC
            // gain-map/tmap support; otherwise encode the base 8-bit.
            boolean main10 = tenBit && width % 512 == 0 && height % 512 == 0
                    && Build.VERSION.SDK_INT >= 36;
            if (tenBit && !main10) {
                Log.d(TAG, "10-bit Ultra HDR base " + width + "x" + height
                        + " downgraded to 8-bit to keep the gain map visible");
            }
            ByteBuffer baseForEncode = main10 ? raw : eightBit;
            float max = normalizeGain(handle);
            UltraHdrHeicEncoder.encodeToFile(dest, baseForEncode, width, height, pixels(handle, true),
                    gainWidth, gainHeight, max, exif, displayP3, main10);
        } else {
            StillHeicEncoder.encodeToFile(dest, base, width, height, ExifBlob.fromExifData(exif),
                    true, exif == null ? null : exif.timingRdf, displayP3, tenBit);
        }
    }

    /** Write the unencoded render for numerical replay comparisons. */
    public synchronized void writeRgba(Path dest, boolean gain) throws IOException {
        requireOpen();
        try (ParcelFileDescriptor out = openOutput(dest)) {
            writePixels(handle, out.getFd(), gain);
        }
    }

    static void writeHeic(Path dest, List<byte[]> parts) throws IOException {
        try (ParcelFileDescriptor out = openOutput(dest)) {
            writeChunks(out.getFd(), parts.toArray(new byte[0][]));
        }
    }

    private static ParcelFileDescriptor openOutput(Path dest) throws IOException {
        return ParcelFileDescriptor.open(dest.toFile(), ParcelFileDescriptor.MODE_WRITE_ONLY
                | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE);
    }

    @Override public synchronized void close() {
        if (handle != 0) {
            release(handle);
            handle = 0;
        }
    }

    private static native void writeChunks(int fd, byte[][] parts) throws IOException;
    private static native void writePixels(long frame, int fd, boolean gain) throws IOException;
    private static native void writeBase(long frame, int fd, int quality, byte[] app1) throws IOException;
    private static native void writeHdr(long frame, int fd, int quality, byte[] exif, String timing) throws IOException;
    private static native ByteBuffer pixels(long frame, boolean gain);
    private static native ByteBuffer pixels8(long frame);
    private static native float normalizeGain(long frame);
    private static native void release(long frame);
}
