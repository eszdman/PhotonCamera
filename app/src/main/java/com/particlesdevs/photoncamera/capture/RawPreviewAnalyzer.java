package com.particlesdevs.photoncamera.capture;

import android.content.SharedPreferences;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.util.Pair;

import androidx.annotation.Keep;

import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.microPipeline.MicroPipeline;
import com.particlesdevs.photoncamera.processing.microPipeline.MicroPipelineStream;
import com.particlesdevs.photoncamera.processing.parameters.FrameNumberSelector;
import com.particlesdevs.photoncamera.util.Log;
import com.particlesdevs.photoncamera.util.RawFormat;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.function.Consumer;

/** A synchronous, read-only tap before a continuous ZSL image enters the ring. */
final class RawPreviewAnalyzer implements ZslCapture.PreviewTap {
    private static final String TAG = "RawPreview";
    private final ZoomController zoom;
    private volatile ImageReader source;
    private CameraCharacteristics characteristics;
    private String sensorId;
    private volatile CaptureController.RawHistogramListener listener;
    private volatile Consumer<int[]> histogram;
    private volatile CaptureResult latestResult;
    private Frame frame;
    private boolean failed;

    RawPreviewAnalyzer(ZoomController zoom) {
        this.zoom = zoom;
    }

    synchronized void setListeners(CaptureController.RawHistogramListener listener, Consumer<int[]> histogram) {
        // Changing the HUD alone should not restart exposure adaptation or the LUT.
        if (this.listener != listener || (listener == null && this.histogram != histogram)) reset();
        this.listener = listener;
        this.histogram = histogram;
    }

    // Called before closing/replacing the reader. Wait for any borrowed direct
    // plane to leave JNI before ImageReader.close() can invalidate its address.
    synchronized void setSource(ImageReader reader, CameraCharacteristics chars, String id) {
        source = reader;
        characteristics = chars;
        sensorId = id;
        reset();
    }

    void detach() {
        setSource(null, null, null);
    }

    private void reset() {
        if (frame != null) {
            if (frame.stream != null) frame.stream.close();
            if (listener != null) listener.onRawReset();
        }
        frame = null;
        latestResult = null;
        failed = false;
    }

    void onPreviewResult(CaptureResult result) {
        if ((listener != null || histogram != null) && source != null) latestResult = result;
    }

    @Override public void onPreviewImage(ImageReader reader, Image image) {
        if (listener == null && histogram == null) return; // No live viewfinder consumer.
        synchronized (this) {
            if ((listener == null && histogram == null) || reader != source || failed) return;
            try {
                if (frame == null) frame = new Frame(characteristics, sensorId);
                if (!frame.sample(image, latestResult)) {
                    failed = true;
                    Log.w(TAG, "Unsupported RAW plane, CFA or levels; skipping scope for this stream");
                }
            } catch (RuntimeException | LinkageError e) {
                failed = true;
                Log.w(TAG, "RAW scope unavailable; continuing ZSL capture", e);
            }
            if (failed && frame != null && frame.stream != null) frame.stream.close();
        }
    }

    /** Reuse the linear RGBA16F grid, metadata and count buffers for the stream. */
    private final class Frame {
        final MicroPipelineStream stream;
        // Histogram-only mode needs one scratch grid, no developer or worker.
        final ByteBuffer linear;
        final int[] counts;
        final float[] staticBlack = new float[4], black = new float[4];
        final int cfa, staticWhite, whiteOverride, blackOverride;
        final boolean dynamicBlack, dynamicWhite;

        int lastIso = -1;
        float variance;
        PreviewColor color;
        PreviewLensShading shading;
        boolean shadingWarning;
        boolean developmentFailed;
        float ratio, focusX, focusY;
        int[] crop;

        Frame(CameraCharacteristics chars, String id) {
            System.loadLibrary("galleryHistogram");
            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            int rotation = orientation == null ? 90 : orientation;
            boolean mirror = Integer.valueOf(CameraCharacteristics.LENS_FACING_FRONT).equals(
                    chars.get(CameraCharacteristics.LENS_FACING));
            Integer pattern = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
            int override = PhotonCamera.getSettings().cfaPattern;
            cfa = override >= 0 ? override : (pattern == null ? -1 : pattern);
            Integer white = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
            staticWhite = white == null ? 1023 : white;
            BlackLevelPattern levels = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
            for (int i = 0; i < 4; i++)
                staticBlack[i] = levels == null ? 64 : levels.getOffsetForIndex(i & 1, i >> 1);
            SharedPreferences prefs = PhotonCamera.getSettingsManagerStatic().getDefaultPreferences();
            String sensor = "pref_sensorconfig_" + id + "_";
            whiteOverride = prefs.getInt(sensor + "whiteleveloverride", -1);
            blackOverride = prefs.getInt(sensor + "blackleveloverride", -1);
            dynamicBlack = prefs.getInt("pref_tunable_parameters_usedynamicblacklevel", 0) != 0;
            dynamicWhite = prefs.getInt("pref_tunable_parameters_usedynamicwhitelevel", 1) != 0;
            if (listener == null) {
                stream = null;
                linear = ByteBuffer.allocateDirect(MicroPipeline.RGBA_BYTES * Short.BYTES);
                counts = new int[3 * 256];
            } else {
                linear = null;
                counts = null;
                stream = new MicroPipelineStream(prefs, listener::onRawHistogram, rotation, mirror,
                        e -> Log.w(TAG, "RAW preview worker error", e));
                listener.onRawWorker(stream);
            }
        }

        // The merged shot's noise estimate isn't available yet. Approximate its
        // variance at middle gray from Camera2 and the expected ZSL stack size.
        float noiseVariance(CaptureResult result, double noiseStrength) {
            try {
                Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
                if (iso == null || iso == lastIso) return variance;
                lastIso = iso;
                variance = 0;
                Pair<Double, Double>[] profile = result.get(CaptureResult.SENSOR_NOISE_PROFILE);
                if (profile == null || profile.length == 0) return 0;
                double total = 0;
                for (int i = 0; i < profile.length; i++) {
                    Pair<Double, Double> p = profile[i];
                    double weight = profile.length == 4 && (i == 1 || i == 2) ? .5 : 1;
                    total += weight * (.5 * p.first + p.second);
                }
                double v = total / Math.min(3, profile.length) * Math.pow(2, noiseStrength)
                        / Math.max(1, FrameNumberSelector.getZslFrames());
                if (v > 0 && v < 1) variance = (float) v;
            } catch (RuntimeException ignored) {
                // Optional metadata must not disable WYSIWYG or the RAW histogram.
                variance = 0;
            }
            return variance;
        }

        boolean sample(Image image, CaptureResult result) {
            int format = image.getFormat();
            if (!RawFormat.isRaw(format)) return false;
            // Use the latest preview levels without waiting for a matching result
            // or taking another image from ZSL. Match capture's packed-level order.
            float[] levels = dynamicBlack && result != null ? result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) : null;
            Integer white = dynamicWhite && result != null ? result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) : null;
            System.arraycopy(levels == null || levels.length != 4 ? staticBlack : levels, 0, black, 0, 4);
            int saturation = RawFormat.adjustLevels(format, white == null ? staticWhite : white, black);
            if (whiteOverride >= 0) saturation = whiteOverride;
            if (blackOverride >= 0) Arrays.fill(black, blackOverride);

            int width = image.getWidth(), height = image.getHeight();
            float z = zoom.getDigitalZoom();
            // CONTROL_ZOOM_RATIO is centered; older SCALER_CROP_REGION can pan.
            float x = Build.VERSION.SDK_INT >= 30 ? .5f : zoom.getFocusX();
            float y = Build.VERSION.SDK_INT >= 30 ? .5f : zoom.getFocusY();
            if (crop == null || ratio != z || focusX != x || focusY != y) {
                crop = ZoomController.computeCropValues(width, height, z, x, y);
                ratio = z;
                focusX = x;
                focusY = y;
            }
            ByteBuffer lensGains = null;
            if (result != null) {
                try {
                    if (shading == null) shading = new PreviewLensShading(characteristics);
                    lensGains = shading.grid(result, width, height, crop, cfa);
                } catch (RuntimeException | LinkageError e) {
                    if (!shadingWarning) Log.w(TAG, "Cannot read lens shading; using unity gains", e);
                    shadingWarning = true;
                }
            }
            // Read borrowed camera memory here. Only a private grid, counts and
            // numeric color snapshot can cross to the development worker.
            MicroPipelineStream.Slot slot = stream == null ? null : stream.acquire();
            if (stream != null && slot == null) return false;
            ByteBuffer grid = slot == null ? linear : slot.linear;
            int[] bins = slot == null ? counts : slot.counts;
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int bits = RawFormat.packedBits(format);
            if (!analyze(buffer, buffer.limit(), width, height, plane.getRowStride(),
                    bits == 0 ? plane.getPixelStride() : 0, bits, cfa, crop[0], crop[1],
                    crop[0] + crop[2], crop[1] + crop[3], black, saturation, grid, bins,
                    lensGains)) return false;
            if (histogram != null) histogram.accept(bins);
            if (slot == null) return true;

            if (!developmentFailed && result != null) {
                try {
                    if (color == null) color = new PreviewColor(characteristics);
                    Settings settings = PhotonCamera.getSettings();
                    slot.setColor(color.matrix(result), color.gains(), (float) settings.saturation,
                            (float) settings.contrastMpy, (float) settings.shadows,
                            noiseVariance(result, settings.noiseRstr));
                } catch (RuntimeException | LinkageError e) {
                    developmentFailed = true;
                    Log.w(TAG, "RAW color unavailable; keeping linear histogram", e);
                }
            }
            stream.submit(slot, image.getTimestamp());
            return true;
        }
    }

    @Keep private static native boolean analyze(ByteBuffer raw, int limit, int width, int height,
            int rowBytes, int pixelBytes, int bits, int cfa, int left, int top, int right, int bottom,
            float[] black, int white, ByteBuffer linear, int[] bins, ByteBuffer lensGains);
}
