package com.particlesdevs.photoncamera.processing;

import android.graphics.ImageFormat;
import android.graphics.Point;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.os.SystemClock;
import com.particlesdevs.photoncamera.util.Log;

import androidx.exifinterface.media.ExifInterface;

import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CameraImageReader;
import com.particlesdevs.photoncamera.capture.CameraImageReader.Frame;
import com.particlesdevs.photoncamera.control.GyroBurst;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.util.Allocator;
import com.particlesdevs.photoncamera.util.BurstArchiveStore;

import com.particlesdevs.photoncamera.util.CrawDefects;
import com.particlesdevs.photoncamera.util.CrawImuRecorder;
import com.particlesdevs.photoncamera.util.CrawMetadata;
import org.json.JSONObject;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;

import com.particlesdevs.photoncamera.settings.TunableInjector;

import static com.particlesdevs.photoncamera.processing.ImageSaverSelector.getImageSaver;
import static com.particlesdevs.photoncamera.processing.ImageSaverSelector.init;

public class ImageSaver {
    /**
     * Image frame buffer
     */
    public static final int JPG_QUALITY = 98;
    private static final String TAG = "ImageSaver";

    public static final ImageSaverSettings SETTINGS = new ImageSaverSettings();

    public SaverImplementation implementation;
    private int imageFormat;
    private int frameCounter = 0;
    private int desiredFrameCount = 0;
    public boolean newBurst = false;

    public void setFrameCount(int desiredFrameCount){
        this.desiredFrameCount = desiredFrameCount;
    }

    public void setImageFormat(int imageFormat) {
        this.imageFormat = imageFormat;
    }

    public void updateFrameCount(int desiredFrameCount){
        this.desiredFrameCount = desiredFrameCount;
        this.implementation.frameCount = desiredFrameCount;
    }

    public int bufferSize(){
        return SaverImplementation.IMAGE_BUFFER.size();
    }

    public ImageSaver(ProcessingEventsListener processingEventsListener) {
        implementation = new DefaultSaver(processingEventsListener);
        init(implementation);
        TunableInjector.inject(SETTINGS);
    }

    public void initProcess(CameraImageReader source) {
        Log.v(TAG, "initProcess()");
        Frame frame;
        try {
            frame = source.acquire();
        } catch (Exception ignored) {
            return;
        }
        if (frame == null) return;
        boolean handedOff = false;
        try {
            if (frameCounter < desiredFrameCount || desiredFrameCount == -1) {
                int format = frame.image().getFormat();
                imageFormat = source.getImageFormat();
                SaverImplementation saver = getImageSaver(format, implementation);
                implementation = saver;
                Log.d(TAG, "Implementation:" + saver);
                saver.frameCount = desiredFrameCount;
                saver.newBurst = newBurst;
                handedOff = true;
                saver.addImage(frame);
            }
        } finally {
            if (!handedOff) frame.close();
        }
        frameCounter++;
    }

    public void runRaw(CameraCharacteristics characteristics, CaptureResult captureResult, CaptureRequest captureRequest, ArrayList<GyroBurst> burstShakiness, int cameraRotation, HashMap<Long, Double> exposures) {
        TunableInjector.inject(SETTINGS);
        implementation.runRaw(imageFormat,characteristics,captureResult, captureRequest,burstShakiness,cameraRotation, exposures);
    }

    public void processStart(CameraCharacteristics characteristics, CaptureResult captureResult, CaptureRequest captureRequest, int cameraRotation) {
        TunableInjector.inject(SETTINGS);
        implementation = ImageSaverSelector.getImageSaver(ImageFormat.RAW_SENSOR, implementation);
        implementation.processStart(imageFormat,characteristics,captureResult, captureRequest,cameraRotation);
    }

    public void processEnd() {
        implementation.processEnd();
    }

    /** Feeds per-frame capture results to the RAW video processor (metadata). */
    public void videoCaptureResult(CaptureResult captureResult) {
        if (implementation instanceof DefaultSaver) {
            ((DefaultSaver) implementation).videoCaptureResult(captureResult);
        }
    }

    public static class Util {
        public static void writeJpegExif(Path file, ParseExif.ExifData exif) throws IOException {
            ExifInterface inter = ParseExif.setJpegAttributes(file.toFile(), exif);
            if (inter == null) throw new IOException("Cannot open rendered JPEG for EXIF");
            if (!exif.timingRdf.isEmpty())
                inter.setAttribute(ExifInterface.TAG_XMP, ProcessingXmp.packet(exif.timingRdf));
            inter.saveAttributes();
        }

        public static boolean saveStackedRaw(Path dngFilePath,
                                             ByteBuffer buffer, Parameters parameters) {
            return saveSingleRaw(dngFilePath, buffer, parameters);
        }

        /**
         * One burst input frame for the DNG archive export.
         * {@code buffer} holds the sensor-domain samples: bit-packed (with
         * {@code packedBits} > 0) or plain little-endian uint16. Owned by the
         * caller, which must keep it alive until the synchronous export finishes.
         */
        public static final class BurstFrame {
            public final ByteBuffer buffer;
            public final int packedBits;
            public final int width, height;
            public final int iso;
            public final double exposureTime; // seconds
            public final double layerMpy;
            public final long timestamp; // nanoseconds

            public BurstFrame(ByteBuffer buffer, int packedBits, int width, int height,
                              int iso, double exposureTime, double layerMpy, long timestamp) {
                this.buffer = buffer;
                this.packedBits = packedBits;
                this.width = width;
                this.height = height;
                this.iso = iso;
                this.exposureTime = exposureTime;
                this.layerMpy = layerMpy;
                this.timestamp = timestamp;
            }
        }

        /** Borrow unpacked merge buffers and reuse one scratch plane for packed frames. */
        private static final class Raw16Planes implements AutoCloseable {
            private ByteBuffer scratch;

            ByteBuffer get(BurstFrame frame) throws IOException {
                if (frame.packedBits == 0) return frame.buffer;
                int pixels = Math.multiplyExact(frame.width, frame.height);
                int bytes = Math.multiplyExact(pixels, 2);
                if (frame.packedBits < 1 || frame.packedBits > 16 || !frame.buffer.isDirect()
                        || frame.buffer.capacity() * 8L < (long) pixels * frame.packedBits)
                    throw new IOException("Invalid packed burst frame");
                if (scratch == null || scratch.capacity() != bytes) {
                    close();
                    scratch = Allocator.allocate(bytes);
                    if (scratch == null) throw new IOException("Burst frame unpack allocation failed");
                }
                scratch.clear();
                Allocator.unpack16(scratch, frame.buffer, pixels, frame.packedBits);
                return scratch;
            }

            @Override public void close() {
                if (scratch != null) Allocator.free(scratch);
                scratch = null;
            }
        }

        public static void saveBurstCraw(String stem, ArrayList<BurstFrame> frames,
                Parameters p, CameraCharacteristics characteristics, CaptureResult result,
                double[] noise, ArrayList<GyroBurst> motion, ImageFrame source) throws IOException {
            try (Raw16Planes planes = new Raw16Planes()) {
                // Successful packing proves the sample range, enabling Live's narrow
                // SIMD path. Never infer a limit for unpacked RAW16 from white level.
                int bitDepth = 0;
                for (BurstFrame frame : frames)
                    bitDepth = Math.max(bitDepth, frame.packedBits == 0 ? 16 : frame.packedBits);
                final int burstBits = bitDepth;
                HashMap<Long, CaptureResult> results = new HashMap<>();
                CrawImuRecorder.Snapshot imu = null;
                if (result != null) results.put(result.get(CaptureResult.SENSOR_TIMESTAMP), result);
                for (GyroBurst record : motion) {
                    if (record.captureResult != null) results.put(record.frameTimestamp, record.captureResult);
                    if (record.imu != null) imu = record.imu;
                }
                final CrawImuRecorder.Snapshot samples = imu;
                // FRAM, LSHD and IMU_ must share a monotonic clock even when the merge
                // selected a later frame as its anchor. Replay restores the merge indices.
                ArrayList<BurstFrame> chronological = new ArrayList<>(frames);
                chronological.sort(java.util.Comparator.comparingLong(f -> f.timestamp));
                long firstTs = chronological.get(0).timestamp;
                BurstFrame reference = frames.get(0);
                CaptureResult anchor = results.get(reference.timestamp);
                JSONObject metadata = BurstCrawMetadata.build(characteristics, anchor,
                        PhotonCamera.getSettings().mCameraID, p, noise, firstTs,
                        samples == null ? 0 : samples.offset, ImagePath.captureDateTime(stem), frames.size(), burstBits);
                metadata.put("photon_anchor", BurstCrawMetadata.exposure(reference, anchor));
                CrawDefects defects = CrawDefects.still(characteristics, p.physicalID, source, p.cfaPattern);
                long shortest = Long.MAX_VALUE;
                for (BurstFrame frame : frames) {
                    JSONObject exposure = BurstCrawMetadata.exposure(frame, results.get(frame.timestamp));
                    shortest = Math.min(shortest, exposure.getLong("exposure_ns"));
                }
                defects.writeCommon(metadata.getJSONObject("sensor"), shortest);
                BurstCrawMetadata encoder = new BurstCrawMetadata(characteristics, metadata.getJSONObject("capture_geometry"));
                BurstArchiveStore.saveCraw(PhotonCamera.getAppContext(), stem, metadata.toString(), writer -> {
                    long end = firstTs;
                    long unpackMs = 0, encodeWriteMs = 0;
                    for (BurstFrame frame : chronological) {
                        long ts = frame.timestamp - firstTs;
                        String frameMetadata;
                        try {
                            CaptureResult matched = results.get(frame.timestamp);
                            JSONObject info = encoder.frame(frame, matched, firstTs, p, writer);
                            defects.writeFrame(info, matched);
                            info.put("photon_merge_index", frames.indexOf(frame));
                            frameMetadata = info.toString();
                            end = Math.max(end, frame.timestamp + info.getLong("exposure_ns")
                                    + info.optLong("rolling_shutter_skew_ns", 0));
                        } catch (org.json.JSONException e) { throw new IOException("Invalid burst metadata", e); }
                        long start = SystemClock.elapsedRealtime();
                        ByteBuffer raw = planes.get(frame);
                        long unpacked = SystemClock.elapsedRealtime();
                        writer.writeRaw16Frame(raw, frame.width, frame.height, p.cfaPattern, ts, frameMetadata,
                                ts == 0 ? CrawMetadata.stillPreview(characteristics, p) : null, burstBits);
                        unpackMs += unpacked - start;
                        encodeWriteMs += SystemClock.elapsedRealtime() - unpacked;
                    }
                    if (samples != null) samples.writeTo(writer::writeImu, firstTs, end);
                    Log.d(TAG, "CRAW " + frames.size() + " frames at " + burstBits + " bits, ms: unpack="
                            + unpackMs + " encode+write=" + encodeWriteMs);
                });
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("Burst CRAW export failed", e);
            }
        }

        /** Saves the merge inputs in one ZIP; borrowed input buffers remain owned by the caller. */
        public static boolean saveBurstZip(String stem, ArrayList<BurstFrame> frames,
                                            Parameters parameters, short[] sensorBlackLevel,
                                            int sensorWhiteLevel, double[] singleFrameNoise) {
            try (Raw16Planes planes = new Raw16Planes()) {
                String description = parameters.burstInputDescription(frames.size());
                String xmp = ProcessingXmp.burstInputPacket("ZIP", frames.size());
                String captureDate = ImagePath.captureDateTime(stem);
                BurstArchiveStore.save(PhotonCamera.getAppContext(), stem, frames.size(), (index, output) -> {
                    BurstFrame frame = frames.get(index);
                    writeBurstFrameDng(output, planes.get(frame), parameters, frame,
                            sensorBlackLevel, sensorWhiteLevel, singleFrameNoise, description, xmp, captureDate);
                });
                return true;
            } catch (Exception e) {
                Log.e(TAG, "Burst ZIP save failed: " + Log.getStackTraceString(e));
                return false;
            }
        }

        /** Writes shared camera metadata with sensor levels and the frame's own ISO/exposure. */
        private static void writeBurstFrameDng(OutputStream output, ByteBuffer raw,
                                                Parameters parameters, BurstFrame frame,
                                                short[] sensorBlackLevel, int sensorWhiteLevel,
                                                double[] singleFrameNoise, String description,
                                                String xmp, String captureDate) {
            DngCreator dngCreator = new DngCreator();
            try {
                dngCreator.setParameters(parameters);
                dngCreator.setCompression(false);
                dngCreator.setBlackLevel(sensorBlackLevel);
                dngCreator.setWhiteLevel(sensorWhiteLevel);
                dngCreator.setIso((short) frame.iso);
                dngCreator.setExposureTime(frame.exposureTime);
                if (singleFrameNoise != null) {
                    dngCreator.setNoiseProfile(singleFrameNoise);
                }
                dngCreator.setDescription(String.format(java.util.Locale.ROOT,
                        "PhotonCamera burst frame layerMpy=%.4f timestamp=%d ns\n\n%s",
                        frame.layerMpy, frame.timestamp, description));
                dngCreator.setXmpPacket(xmp);
                if (captureDate != null) dngCreator.setDateTime(captureDate);
                dngCreator.writeBuffer(output, raw, frame.width, frame.height);
            } finally {
                dngCreator.close();
            }
        }
        public static boolean saveSingleRaw(Path dngFilePath,
                                            ImageFrame image,
                                            CameraCharacteristics characteristics,
                                            CaptureResult captureResult,
                                            int cameraRotation) {
            Parameters parameters = new Parameters();
            parameters.setRawSource(image);
            parameters.FillConstParameters(characteristics, new Point(image.width, image.height));
            parameters.setCropDetails(image.cropOriginX, image.cropOriginY);
            if (image.fullWidth > 0 && image.fullHeight > 0) {
                parameters.setFullRawSize(image.fullWidth, image.fullHeight);
            }
            int iso = captureResult.get(CaptureResult.SENSOR_SENSITIVITY);
            parameters.FillDynamicParameters(captureResult, null, iso);
            parameters.cameraRotation = cameraRotation;
            Log.d(TAG, "Camera rotation: " + parameters.cameraRotation);
            Log.d(TAG, "activearr:" + characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE));
            Log.d(TAG, "precorr:" + characteristics.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE));
            return saveSingleRaw(dngFilePath, image.buffer, parameters);
        }

        public static boolean saveSingleRaw(Path dngFilePath,
                                            ByteBuffer buffer, Parameters parameters) {
            try {
                DngCreator dngCreator = new DngCreator();
                try {
                    dngCreator.setParameters(parameters);
                    dngCreator.setCompression(true);
                    try (OutputStream output = openDngOutput(dngFilePath)) {
                        dngCreator.writeBuffer(output, buffer, parameters.rawSize.x, parameters.rawSize.y);
                    }
                } finally {
                    dngCreator.close();
                }
                return true;
            } catch (IOException e) {
                logDngFailure(dngFilePath, e);
                return false;
            } catch (RuntimeException e) {
                // DngCreator wraps stream write failures. Preserve the caller's error handling.
                logDngFailure(dngFilePath, e);
                throw e;
            }
        }

        static OutputStream openDngOutput(Path path) throws IOException {
            // The RAW directory can disappear after camera startup.
            Path parent = path.getParent();
            if (parent != null) Files.createDirectories(parent);
            return Files.newOutputStream(path);
        }

        static void logDngFailure(Path path, Exception failure) {
            String directory;
            try {
                Path parent = path.toAbsolutePath().getParent();
                directory = parent == null ? "no parent" : parent
                        + " exists=" + Files.exists(parent)
                        + " isDirectory=" + Files.isDirectory(parent)
                        + " readable=" + Files.isReadable(parent)
                        + " writable=" + Files.isWritable(parent)
                        + " usableBytes=" + parent.toFile().getUsableSpace();
            } catch (RuntimeException probeFailure) {
                // A denied directory probe must not hide the original save error.
                directory = "unavailable (" + probeFailure + ")";
            }
            Log.e(TAG, "DNG save failed: path=" + path + " parent=" + directory, failure);
        }
    }
}
