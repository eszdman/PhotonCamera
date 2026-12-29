package com.particlesdevs.photoncamera.processing;

import android.graphics.ImageFormat;
import com.particlesdevs.photoncamera.BuildConfig;
import com.particlesdevs.photoncamera.util.RawFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.media.Image;
import com.particlesdevs.photoncamera.util.Log;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CaptureController;
import com.particlesdevs.photoncamera.capture.ZoomController;
import com.particlesdevs.photoncamera.control.GyroBurst;
import com.particlesdevs.photoncamera.processing.parameters.IsoExpoSelector;
import com.particlesdevs.photoncamera.util.Allocator;

import java.nio.ByteBuffer;

public class ImageFrame {
    public ByteBuffer buffer;
    public short[] rawSamples; // Only for a live packed burst; no reference to the camera plane.
    /** True once {@code buffer} was swapped for the white/black-level
     * normalized fp16 copy created by Allocator.createF16 (ESD4D does this
     * on demand); the buffer is same-size half floats either way. */
    public boolean fp16;
    /** True when this buffer was reduced by the four-tap Bayer sum at capture time. */
    public boolean binned;
    /**
     * Effective bit depth of {@link #buffer} when the frame is packed
     * (Android RAW10/12/14, LSB-first otherwise; see {@link Allocator#packBits}); 0 means the
     * buffer holds plain little-endian 16-bit samples.
     */
    public int packedBits = 0;
    /** Original ImageReader format, unchanged by decoding or software packing. */
    public int sourceFormat;
    public long timestamp;
    public int width, height;
    /** Camera stream dimensions before aspect cropping, zoom or software binning. */
    public int sourceWidth, sourceHeight;
    /** Offset of this frame's crop within the full sensor frame (0,0 when uncropped). */
    public int cropOriginX;
    public int cropOriginY;
    /** Full-frame (uncropped) dimensions; 0 when not derived from a crop. */
    public int fullWidth;
    public int fullHeight;
    public GyroBurst frameGyro;
    public float[][][] BlurKernels;
    public double posx, posy;
    public double rX, rY, rZ;
    public double[] HomographyMatrix;
    public double rotation;
    public int number;
    public IsoExpoSelector.ExpoPair pair;

    public long getTimestamp() {
        return timestamp;
    }

    public ImageFrame(ByteBuffer in, int format, int width, int row_stride, int shift, int capacity, int cfa) {
        this(in, format, width, row_stride, shift, capacity, cfa, Allocator.binning);
    }

    public ImageFrame(ByteBuffer in, int format, int width, int row_stride, int shift, int capacity,
                      int cfa, boolean binned) {
        this(in, format, width, row_stride, shift, capacity, cfa, binned, 0);
    }

    /** A positive burst white level opts into packed storage. Single shots stay uint16. */
    public ImageFrame(ByteBuffer in, int format, int width, int rowStride, int shift, int capacity,
                      int cfa, boolean binned, int burstWhiteLevel) {
        this.sourceFormat = format;
        this.binned = binned;
        int height = rowStride > 0 ? capacity / rowStride : 0;
        this.width = binned ? width / 2 : width;
        this.height = binned ? height / 2 : height;
        int cameraBits = RawFormat.packedBits(format);
        if (!binned && burstWhiteLevel > 0 && (width & 3) == 0) {
            // Keep only active bytes, not the ImageReader buffer or its row padding.
            if (cameraBits != 0) {
                if (BuildConfig.RAW_TELEMETRY) rawSamples = new short[32];
                buffer = Allocator.allocateAndCopyCrop(width / 4 * (cameraBits / 2), height, in, rowStride,
                        shift, cameraBits, rawSamples);
                if (buffer == null) throw new IllegalStateException("Cannot copy RAW" + cameraBits + " burst plane");
                packedBits = cameraBits;
                return;
            }
            int bits = burstPackingBits(burstWhiteLevel, false);
            if (format == ImageFormat.RAW_SENSOR && (bits == 10 || bits == 12)) {
                buffer = Allocator.packCameraRows(in, width, height, rowStride, shift, bits, PhotonCamera.DEBUG);
                if (buffer != null) {
                    packedBits = bits;
                    return;
                }
                // An out-of-range code must survive intact. Keep the uint16 fallback.
                burstWhiteLevel = 0;
            }
        }
        if (cameraBits != 0) {
            buffer = Allocator.decodeCameraRows(in, width, height, rowStride, shift, cameraBits, binned, cfa);
        } else if (format == ImageFormat.RAW_SENSOR && (!binned || rowStride != width * Short.BYTES || shift != 0)) {
            buffer = binned ? Allocator.allocateAndCopyCropBinning(width, height, in, rowStride, shift, cfa)
                    : Allocator.allocateAndCopyCrop(width * Short.BYTES, height, in, rowStride, shift, 0, null);
        } else {
            buffer = binned ? Allocator.allocateAndCopyBinning(capacity, in, width, height, rowStride, cfa)
                    : Allocator.allocateAndCopy(capacity, in, shift);
        }
        if (buffer == null) throw new IllegalStateException("Cannot copy camera plane");
        buffer.position(0);
        if (burstWhiteLevel > 0) packBurstAtArrival(this, burstWhiteLevel, PhotonCamera.DEBUG);
    }

    public static int burstWhiteLevel(int format) {
        int bits = RawFormat.packedBits(format);
        if (bits != 0) return (1 << bits) - 1;
        if (format != ImageFormat.RAW_SENSOR) return 0;
        try {
            CameraCharacteristics chars = CaptureController.mCameraCharacteristics;
            Integer white = chars == null ? null : chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL);
            return white == null ? 0 : white;
        } catch (Exception ignored) {
            return 0;
        }
    }

    /**
     * Sensor CFA arrangement read directly from
     * {@link CameraCharacteristics#SENSOR_INFO_COLOR_FILTER_ARRANGEMENT}:
     * 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR; -1 when unavailable (the native
     * binning kernels then keep the legacy phase-pure green behaviour).
     * Pass the returned value into the binning ImageFrame paths.
     */
    public static int cfaPatternFromSensor() {
        try {
            CameraCharacteristics characteristics = CaptureController.mCameraCharacteristics;
            Integer cfa = characteristics != null
                    ? characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
                    : null;
            return cfa != null ? cfa : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public ImageFrame(ByteBuffer in) {
        ByteBuffer direct = Allocator.allocateAndCopy(in.capacity(), in, 0);
        direct.position(0);
        buffer = direct;
    }

    /**
     * Builds an {@link ImageFrame} that contains only a rectangular sub-region
     * of the source frame. The crop is expressed in the source buffer's logical
     * pixel space (the same width/height reported by {@link android.media.Image}).
     * This is the single place where a digital-zoom crop is taken out of the RAW
     * buffer, and because the stored JPEG and DNG both derive from this frame,
     * a single crop crops both outputs.
     *
     * @param in        source (uncropped) buffer
     * @param format    ImageFormat of the source (RAW_SENSOR or RAW10/12/14)
     * @param srcWidth  logical pixel width of the source
     * @param srcHeight logical pixel height of the source
     * @param rowStride source row stride in bytes
     * @param pixelStride source pixel stride in bytes
     * @param crop      crop rectangle in source pixel space (clamped inside)
     * @param binning   whether to additionally apply 2x2 Bayer binning
     * @param cfa       sensor CFA arrangement (0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR;
     *                  -1 keeps the legacy phase-pure green binning)
     * @return a frame whose buffer is the tightly-packed cropped region
     */
    public static ImageFrame fromCrop(ByteBuffer in, int format, int srcWidth, int srcHeight,
                                      int rowStride, int pixelStride, Rect crop, boolean binning,
                                      int cfa) {
        return fromCrop(in, format, srcWidth, srcHeight, rowStride, pixelStride, crop, binning, cfa, 0);
    }

    static ImageFrame fromCrop(ByteBuffer in, int format, int srcWidth, int srcHeight,
                               int rowStride, int pixelStride, Rect crop, boolean binning,
                               int cfa, int burstWhiteLevel) {
        int left = Math.max(0, crop.left);
        int top = Math.max(0, crop.top);
        int right = Math.min(srcWidth, crop.right);
        int bottom = Math.min(srcHeight, crop.bottom);
        int cropW = Math.max(0, right - left);
        int cropH = Math.max(0, bottom - top);
        if (cropW <= 0 || cropH <= 0) {
            ImageFrame frame = new ImageFrame(in, format, srcWidth, rowStride, 0,
                    Math.multiplyExact(rowStride, srcHeight), cfa, binning, burstWhiteLevel);
            frame.sourceWidth = srcWidth;
            frame.sourceHeight = srcHeight;
            return frame;
        }
        left = cropW % 2 == 0 ? left : Math.max(0, left + 1);
        top = cropH % 2 == 0 ? top : Math.max(0, top + 1);
        right = left + (cropW % 2 == 0 ? cropW : cropW - 1);
        bottom = top + (cropH % 2 == 0 ? cropH : cropH - 1);
        cropW = right - left;
        cropH = bottom - top;
        int cameraBits = RawFormat.packedBits(format);
        if (cameraBits != 0 || binning) {
            cropW &= ~3;
            cropH &= ~3;
            if (cropW < 4) cropW = 4;
            if (cropH < 4) cropH = 4;
            left &= ~3;
            top &= ~3;
        }

        synchronized (Allocator.class) { Allocator.binning = binning; }
        int colBytes = cameraBits != 0 ? (left / 4) * (cameraBits / 2) : left * Short.BYTES;
        int shift = Math.addExact(Math.multiplyExact(rowStride, top), colBytes);
        ImageFrame frame = new ImageFrame(in, format, cropW, rowStride, shift,
                Math.multiplyExact(rowStride, cropH), cfa, binning, burstWhiteLevel);
        frame.sourceWidth = srcWidth;
        frame.sourceHeight = srcHeight;
        frame.cropOriginX = left;
        frame.cropOriginY = top;
        return frame;
    }

    /**
     * Convenience overload of {@link #fromCrop(ByteBuffer, int, int, int, int, int, Rect, boolean, int)}
     * that takes a pre-computed {@link ZoomController.CropRegion} (which carries the
     * crop origin and dimensions) instead of a {@link Rect}.
     */
    public static ImageFrame fromCrop(ByteBuffer in, int format, int srcWidth, int srcHeight,
                                      int rowStride, int pixelStride,
                                      ZoomController.CropRegion crop, boolean binning, int cfa) {
        return fromCrop(in, format, srcWidth, srcHeight, rowStride, pixelStride, crop, binning, cfa, 0);
    }

    public static ImageFrame fromCrop(ByteBuffer in, int format, int srcWidth, int srcHeight,
                                      int rowStride, int pixelStride, ZoomController.CropRegion crop,
                                      boolean binning, int cfa, int burstWhiteLevel) {
        Rect rect = new Rect(crop.originX, crop.originY,
                crop.originX + crop.width, crop.originY + crop.height);
        ImageFrame frame = fromCrop(in, format, srcWidth, srcHeight, rowStride, pixelStride, rect, binning, cfa, burstWhiteLevel);
        if (frame == null) return null;
        frame.fullWidth = crop.fullWidth;
        frame.fullHeight = crop.fullHeight;
        return frame;
    }

    // Beyond 12 bits the small saving is not worth another pass over uint16.
    // This applies to four-tap sums too, not to already packed RAW14 input.
    private static int burstPackingBits(int whiteLevel, boolean binned) {
        if (whiteLevel <= 0 || whiteLevel > (binned ? 1023 : 4095)) return 0;
        return 32 - Integer.numberOfLeadingZeros(binned ? whiteLevel * 4 : whiteLevel);
    }

    /** Pack tightly stored sensor pixels losslessly for native burst collection. */
    public static void packBurstAtArrival(ImageFrame frame, int whiteLevel, boolean verify) {
        if (frame == null || frame.buffer == null || frame.fp16 || frame.packedBits > 0) return;
        if (frame.buffer.capacity() != (long) frame.width * frame.height * 2) return;
        int packBits = burstPackingBits(whiteLevel, frame.binned);
        if (packBits == 0) return;
        ByteBuffer packed = Allocator.packBits(frame.buffer, frame.width * frame.height,
                packBits, verify);
        if (packed == null) return;
        Allocator.free(frame.buffer);
        frame.buffer = packed;
        frame.packedBits = packBits;
    }

    public void close() {
        if (buffer != null) {
            Allocator.free(buffer);
            buffer = null;
        } else {
            Log.d("ImageFrame", "Buffer is already null, nothing to close.");
        }
    }
}
