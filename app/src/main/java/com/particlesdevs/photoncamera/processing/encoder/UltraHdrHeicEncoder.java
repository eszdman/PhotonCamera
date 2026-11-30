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
    /** QTI still HEIC encoder input padding grid. */
    private static final int HEIC_GRID = 512;
    /** Platform release with the HEIC Ultra HDR/tmap gain-map stack. */
    private static final int MIN_API_10BIT_GAINMAP = 36;

    private UltraHdrHeicEncoder() {}

    /**
     * True when an exact-size Main10 base can carry a visible HEIF gain map.
     * The QTI encoder pads non-grid frames and adds a clap; some Android HEIF
     * readers then report Ultra HDR but never apply the boost. Keep 10-bit
     * only for grid-exact sizes on API 36+.
     */
    static boolean tenBitBaseKeepsGainMap(int width, int height, int api) {
        return width > 0 && height > 0
                && width % HEIC_GRID == 0 && height % HEIC_GRID == 0
                && api >= MIN_API_10BIT_GAINMAP;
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
            // Base: Exif and XMP are injected by the merge.
            StillHeicEncoder.encodeToFile(baseTmp.toPath(), sdr,
                    width, height, null, false, displayP3, baseTenBit);

            // Gain: full size, same depth as the base, so the declared tmap
            // pixi matches the stream.
            StillHeicEncoder.encodeToFile(gainTmp.toPath(), gain,
                    gainWidth, gainHeight, null, false);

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
