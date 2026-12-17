package com.particlesdevs.photoncamera.processing.encoder;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.util.Log;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Single dispatch point for the rendered still (both HDRX and Unlimited
 * pipelines). Contract:
 *
 * <ul>
 *   <li>JPEG modes behave exactly as before (SDR q98 / Ultra HDR JPEG).</li>
 *   <li>HEIC modes need API 28+ HEVC encode; HEIC + gain map needs API 34+.
 *       On API 28–33 with UltraHDR ON, HEIC saves as SDR HEIC (format wins).</li>
 *   <li>Failures fall back within the same container; a runtime HEIC failure
 *       last-resorts to a JPEG sibling so the shot is never lost.</li>
 * </ul>
 */
public final class StillEncoder {

    private static final String TAG = "StillEncoder";

    private StillEncoder() {}

    /**
     * Tells the user that the requested HEIC encode failed and a JPEG was
     * written instead. Posted to the main looper (encoding runs on a worker).
     */
    private static void notifyHeicFallback() {
        try {
            Context ctx = PhotonCamera.getAppContext();
            if (ctx == null) {
                return;
            }
            String msg = ctx.getString(R.string.heic_failed_saved_jpeg);
            new Handler(Looper.getMainLooper()).post(
                    () -> Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show());
        } catch (Throwable ignored) {
        }
    }

    public static final class Result {
        public final boolean saved;
        public final Path file;

        Result(boolean saved, Path file) {
            this.saved = saved;
            this.file = file;
        }
    }

    public static Result encodeStill(Path dest, NativeFrame frame, ParseExif.ExifData exif, boolean heic) {
        // A replay may use different settings from the live camera, or finish after a settings change.
        return encodeStill(dest, frame, exif, heic, frame.isDisplayP3());
    }

    public static Result encodeStill(Path dest, NativeFrame frame, ParseExif.ExifData exif,
            boolean heic, boolean displayP3) {
        if (displayP3 && exif != null) {
            // An ICC profile carries the actual color space; EXIF's sRGB tag
            // would contradict it.
            exif.COLOR_SPACE = String.valueOf(
                    androidx.exifinterface.media.ExifInterface.COLOR_SPACE_UNCALIBRATED);
        }
        Path output = dest;
        Path temp = null;
        try {
            frame.applyReplayProcessing(exif);
            temp = Files.createTempFile(dest.toAbsolutePath().getParent(), ".photon-", heic ? ".heic" : ".jpg");
            if (heic) {
                try {
                    saveHeic(temp, frame, exif, displayP3);
                } catch (Exception | OutOfMemoryError failure) {
                    Log.w(TAG, "HEIC failed, saving JPEG: " + failure);
                    String name = dest.getFileName().toString();
                    int dot = name.lastIndexOf('.');
                    output = dest.resolveSibling((dot > 0 ? name.substring(0, dot) : name) + ".jpg");
                    frame.saveJpeg(temp, exif, false);
                    if (displayP3) JpegColorProfile.ensureDisplayP3(temp);
                }
            } else {
                saveJpeg(temp, frame, exif, displayP3);
            }
            publish(temp, output);
            if (heic && !output.equals(dest)) notifyHeicFallback();
            return new Result(true, output);
        } catch (Exception | OutOfMemoryError failure) {
            Log.e(TAG, "Failed to save " + output, failure);
            return new Result(false, output);
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); }
                catch (IOException e) { Log.w(TAG, "Cannot remove " + temp, e); }
            }
        }
    }

    private static void saveHeic(Path dest, NativeFrame frame, ParseExif.ExifData exif,
            boolean displayP3) throws Exception {
        if (frame.hasGainMap() && HeicSupport.isUltraHdrHeicSupported()) {
            try {
                frame.saveHeic(dest, exif, true, displayP3);
                return;
            } catch (Exception | OutOfMemoryError failure) {
                Log.w(TAG, "Ultra HDR HEIC failed, saving SDR HEIC: " + failure);
            }
        }
        // The Ultra HDR attempt may have failed because the Main10 base was
        // unavailable; the SDR fallback is always an exact 8-bit encode.
        frame.saveHeic(dest, exif, false, displayP3, false);
    }

    private static void saveJpeg(Path dest, NativeFrame frame, ParseExif.ExifData exif,
            boolean displayP3) throws IOException {
        if (frame.hasGainMap()) {
            try {
                frame.saveJpeg(dest, exif, true);
                if (displayP3) JpegColorProfile.ensureDisplayP3(dest);
                return;
            } catch (Exception | OutOfMemoryError failure) {
                Log.w(TAG, "Ultra HDR JPEG failed, saving SDR JPEG: " + failure);
            }
        }
        frame.saveJpeg(dest, exif, false);
        if (displayP3) JpegColorProfile.ensureDisplayP3(dest);
    }

    static void publish(Path temp, Path output) throws IOException {
        try {
            Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
