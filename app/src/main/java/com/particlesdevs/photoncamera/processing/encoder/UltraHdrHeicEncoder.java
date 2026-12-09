package com.particlesdevs.photoncamera.processing.encoder;

import android.os.Build;

import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.util.Log;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/** Encodes the native base and normalized gain planes with the device HEIC codec. */
public final class UltraHdrHeicEncoder {

    private static final String TAG = "UltraHdrHeicEncoder";
    /** Platform release with the HEIC Ultra HDR/tmap gain-map stack. */
    private static final int MIN_API_10BIT_GAINMAP = 36;

    private UltraHdrHeicEncoder() {}

    /**
     * True when a Main10 base can be used for Ultra HDR on this platform.
     * The QTI buffer encoder pads to its 512 grid; the HEIF mux rewrites the
     * grid descriptor and ispe to the requested display extent, so arbitrary
     * sizes keep a visible gain map. Keep the API gate for the platform HEIC
     * tmap reader stack.
     */
    static boolean tenBitBaseKeepsGainMap(int width, int height, int api) {
        return width > 0 && height > 0 && api >= MIN_API_10BIT_GAINMAP;
    }

    static boolean tenBitBaseKeepsGainMap(int width, int height) {
        return tenBitBaseKeepsGainMap(width, height, Build.VERSION.SDK_INT);
    }

    public static void encodeToFile(Path dest, ByteBuffer sdr, int width, int height,
            ByteBuffer gain, int gainWidth, int gainHeight, float max, ParseExif.ExifData exif) throws Exception {
        encodeToFile(dest, sdr, width, height, gain, gainWidth, gainHeight, max, exif, false, false);
    }

    public static void encodeToFile(Path dest, ByteBuffer sdr, int width, int height,
            ByteBuffer gain, int gainWidth, int gainHeight, float max, ParseExif.ExifData exif,
            boolean displayP3) throws Exception {
        encodeToFile(dest, sdr, width, height, gain, gainWidth, gainHeight, max, exif, displayP3, false);
    }

    public static void encodeToFile(Path dest, ByteBuffer sdr, int width, int height,
            ByteBuffer gain, int gainWidth, int gainHeight, float max, ParseExif.ExifData exif,
            boolean displayP3, boolean baseTenBit) throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            throw new UnsupportedOperationException("HEIC Ultra HDR needs API 34+");
        }
        if (!HeicSupport.isUltraHdrHeicSupported()) {
            throw new UnsupportedOperationException("HEIC Ultra HDR not supported on this device");
        }
        File baseTmp = File.createTempFile("uhdr_heic_base_", ".heic");
        File gainTmp = null;
        try {
            gainTmp = File.createTempFile("uhdr_heic_gain_", ".heic");
            final Path gainPath = gainTmp.toPath();
            // The gain encode is independent of the base encode (separate
            // codec instance and temp file), so run it concurrently: the
            // total encode time is the slower of the two instead of the sum.
            // Gain: full size, same depth as the base, so the declared tmap
            // pixi matches the stream.
            final Throwable[] gainError = new Throwable[1];
            Thread gainThread = new Thread(() -> {
                try {
                    StillHeicEncoder.encodeToFile(gainPath, gain,
                            gainWidth, gainHeight, null, false);
                } catch (Throwable t) {
                    gainError[0] = t;
                }
            }, "UhdrGainEncode");
            gainThread.start();
            Throwable baseError = null;
            try {
                // Base: Exif and XMP are injected by the merge.
                StillHeicEncoder.encodeToFile(baseTmp.toPath(), sdr,
                        width, height, null, false, displayP3, baseTenBit);
            } catch (Throwable t) {
                baseError = t;
            }
            try {
                gainThread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
            if (baseError != null) {
                if (baseError instanceof Exception) throw (Exception) baseError;
                throw new Exception("base HEIC encode failed", baseError);
            }
            if (gainError[0] != null) {
                if (gainError[0] instanceof Exception) throw (Exception) gainError[0];
                throw new Exception("gain HEIC encode failed", gainError[0]);
            }

            byte[] baseBytes = Files.readAllBytes(baseTmp.toPath());
            byte[] gainBytes = Files.readAllBytes(gainTmp.toPath());
            Log.d(TAG, "HEIC mux inputs: base=" + (baseBytes.length / 1024)
                    + "KB gain=" + (gainBytes.length / 1024) + "KB");
            UltraHdrHeicContainer.Inputs in = new UltraHdrHeicContainer.Inputs();
            in.baseHeic = baseBytes;
            in.gainHeic = gainBytes;
            in.baseW = width;
            in.baseH = height;
            in.gainW = gainWidth;
            in.gainH = gainHeight;
            in.gainMapMin = 0f;
            in.gainMapMax = max;
            in.hdrCapacityMax = max;
            in.displayP3 = displayP3;
            in.baseTenBit = baseTenBit;
            in.exifPayload = ExifBlob.fromExifData(exif);
            in.timingRdf = exif == null ? null : exif.timingRdf;
            if (in.exifPayload != null) {
                Log.d(TAG, "HEIC EXIF blob: " + in.exifPayload.length + " bytes"
                        + (ExifBlob.hasTiffPayload(in.exifPayload) ? " (TIFF ok)" : " (TIFF BAD)"));
            } else {
                Log.e(TAG, "EXIF blob null, HEIC will carry no EXIF");
            }
            NativeFrame.writeHeic(dest, UltraHdrHeicContainer.mergeParts(in));
            int[] primary = UltraHdrHeicContainer.displaySize(
                    Files.readAllBytes(dest));
            if (primary[0] != width || primary[1] != height) {
                throw new IllegalStateException("merged HEIC dimensions "
                        + primary[0] + "x" + primary[1]
                        + " != expected " + width + "x" + height);
            }
        } finally {
            // noinspection ResultOfMethodCallIgnored
            baseTmp.delete();
            // noinspection ResultOfMethodCallIgnored
            if (gainTmp != null) gainTmp.delete();
        }
        Log.d(TAG, "HEIC Ultra HDR written: " + dest);
    }

}
