package com.particlesdevs.photoncamera.processing.encoder;

import android.graphics.Bitmap;
import android.os.ParcelFileDescriptor;
import androidx.annotation.Keep;

import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.processing.ImageSaver;
import com.particlesdevs.photoncamera.processing.ProcessingXmp;
import com.particlesdevs.photoncamera.processing.ultrahdr.UltraHdrEncoder;
import com.particlesdevs.photoncamera.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Owns a completed Vulkan readback until the capture processor finishes saving the JPEG. */
@Keep
public final class NativeJpeg implements AutoCloseable {
    private long handle;
    private int width, height;
    private boolean hasGainMap;

    private synchronized void adopt(long frame, int w, int h, boolean gain) {
        if (handle != 0) throw new IllegalStateException("Capture already owns a JPEG frame");
        width = w;
        height = h;
        hasGainMap = gain;
        handle = frame;
    }

    public synchronized boolean isReady() { return handle != 0; }

    synchronized void save(Path dest, ParseExif.ExifData exif) throws IOException {
        if (!isReady()) throw new IllegalStateException("Missing JPEG frame");
        Path temp = Files.createTempFile(dest.toAbsolutePath().getParent(), ".photon-", ".jpg");
        try {
            boolean hdrWritten = false;
            if (hasGainMap) {
                try {
                    float[] max = new float[1];
                    byte[][] parts = hdrParts(handle, UltraHdrEncoder.JPEG_QUALITY, max);
                    byte[] hdr = UltraHdrEncoder.assemble(parts[0], parts[1], width, height, exif, 0f, max[0], max[0]);
                    Files.write(temp, hdr);
                    hdrWritten = true;
                } catch (IOException | RuntimeException | OutOfMemoryError failure) {
                    Log.w("StillEncoder", "Native Ultra HDR encode failed, saving SDR JPEG: " + failure);
                }
            }
            if (!hdrWritten) {
                byte[] app1 = null;
                if (exif != null) {
                    exif.setRenderedJpeg(width, height, ImageSaver.JPG_QUALITY);
                    app1 = ParseExif.buildApp1Segment(exif);
                    if (app1 != null && !exif.timingRdf.isEmpty()) {
                        byte[] xmp = ProcessingXmp.app1(ProcessingXmp.packet(exif.timingRdf).getBytes(StandardCharsets.UTF_8));
                        app1 = ByteBuffer.allocate(app1.length + xmp.length).put(app1).put(xmp).array();
                    }
                }
                try (ParcelFileDescriptor out = ParcelFileDescriptor.open(temp.toFile(),
                        ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE)) {
                    writeBase(handle, out.getFd(), ImageSaver.JPG_QUALITY, app1);
                }
                // If the metadata helper failed, preserve the tags using the existing file writer.
                if (exif != null && app1 == null)
                    ImageSaver.Util.writeJpegExif(temp, width, height, ImageSaver.JPG_QUALITY, exif);
            }
            try {
                Files.move(temp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    synchronized Bitmap fallbackBitmap() {
        if (!isReady()) throw new IllegalStateException("Missing JPEG frame");
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        copyBase(handle, bitmap);
        return bitmap;
    }

    @Override public synchronized void close() {
        if (handle != 0) {
            release(handle);
            handle = 0;
        }
    }

    private static native void writeBase(long frame, int fd, int quality, byte[] app1) throws IOException;
    private static native byte[][] hdrParts(long frame, int quality, float[] gainMax) throws IOException;
    private static native void copyBase(long frame, Bitmap bitmap);
    private static native void release(long frame);
}
