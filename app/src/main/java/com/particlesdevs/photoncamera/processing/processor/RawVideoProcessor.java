package com.particlesdevs.photoncamera.processing.processor;

import android.annotation.SuppressLint;
import android.graphics.ImageFormat;
import android.graphics.Point;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.media.Image;
import android.os.StatFs;

import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CameraImageReader.Frame;
import com.particlesdevs.photoncamera.processing.DngCreator;
import com.particlesdevs.photoncamera.processing.ImageSaver;
import com.particlesdevs.photoncamera.processing.ProcessingEventsListener;
import com.particlesdevs.photoncamera.settings.DynamicNoiseStore;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.util.CrawNoiseModel;
import com.particlesdevs.photoncamera.util.FlacAudioRecorder;
import com.particlesdevs.photoncamera.util.Log;
import com.particlesdevs.photoncamera.util.CrawDefects;
import com.particlesdevs.photoncamera.util.CrawWriter;
import com.particlesdevs.photoncamera.util.CrawMetadata;
import com.particlesdevs.photoncamera.util.CrawImuRecorder;
import com.particlesdevs.photoncamera.util.SimpleStorageHelper;
import com.particlesdevs.photoncamera.processing.render.Parameters;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class RawVideoProcessor extends ProcessorBase {
    private static final String TAG = "RawVideoProcessor";
    public static int videoCounter = 1;

    private final FlacAudioRecorder rawAudioRecorder = new FlacAudioRecorder();

    private volatile boolean fillParams = false;
    private Path outputFolder;
    private int writeBufferSize = 16;
    private int writeBufferCounter = 0;
    private final AtomicInteger pendingWrites = new AtomicInteger(0);
    private volatile ByteBuffer[] dngBuffers = null;
    private volatile ByteBuffer[] rawBuffers = null;
    private DngCreator dngCreator = null;
    private ExecutorService writeExecutor = null;
    private boolean isRecording = false;

    private long recordingStartMs = 0;    private long availableBytesAtStart = 0;
    private int frameWidth = 0;
    private int frameHeight = 0;
    private static final int BITS_PER_SAMPLE = 10;
    private Parameters parameters;

    // CRAW lifecycle: validate the Bayer layout on the writer thread, then
    // resolve geometry and the time origin from the first admitted image.
    // The first write opens the container without blocking the camera handler.
    // Failure stops admission; after videoEnd, late images are simply closed.
    private static final int CRAW_INITIALIZING = 0;
    private static final int CRAW_WAITING_FOR_GEOMETRY = 1;
    private static final int CRAW_READY = 2;
    private static final int CRAW_FAILED = 3;
    private static final int CRAW_ENDED = 4;
    // Two-stage frame pipeline: parallel encoders read the camera Image in
    // place and release it as soon as encoding finishes (before any disk IO),
    // while a single ordered writer appends the encoded slots to the file.
    // The slot pool is the write-latency shock absorber: admission pauses
    // only when every slot is awaiting disk, so the depth must cover FUSE
    // stalls (cold-start writes can take ~80ms; warm spikes 30-50ms).
    private static final int CRAW_ENCODER_THREADS = 2;
    private static final int CRAW_SLOT_COUNT = 6;
    private final AtomicInteger crawState = new AtomicInteger(CRAW_ENDED);
    private final AtomicInteger crawHeldImages = new AtomicInteger(0);
    private final java.util.concurrent.ConcurrentLinkedQueue<Integer> crawFreeSlots =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private String containerMode = PreferenceKeys.CONTAINER_DNG;
    private String crawPath;
    private CrawWriter crawWriter;                 // owned by the writer thread
    private ExecutorService crawEncodeExecutor;
    private ByteBuffer[] crawSlots;                 // lazily allocated worst-case buffers
    private int crawSlotCapacity;
    private int crawMaxInFlight = 1;
    private int crawWidth, crawHeight, crawCropTop, crawCropHeight, crawStride;
    private boolean crawRaw10, crawBin;
    private CrawMetadata crawMetadata;
    private CrawDefects crawDefects;
    private CrawImuRecorder crawImu;
    private long crawSensorTimeOffsetNs;
    private int crawCfa;
    private volatile boolean crawFailed;

    private boolean isCrawMode() { return PreferenceKeys.isCrawContainer(containerMode); }
    private int crawCodec() {
        return PreferenceKeys.CONTAINER_CRAW_DENSE.equals(containerMode) ? CrawWriter.CODEC_DENSE : CrawWriter.CODEC_LIVE;
    }
    // Per-frame capture results keyed by SENSOR_TIMESTAMP, matched at write
    // time to embed exposure/ISO/white balance metadata in each frame.
    private final java.util.TreeMap<Long, CaptureResult> crawResults = new java.util.TreeMap<>();
    // Embedded audio: PCM chunks queue here (nanoTime-based timestamps) and
    // are appended to the container on the single writer thread.
    private static final int CRAW_MAX_AUDIO_CHUNKS = 1024;
    private static final class CrawAudioChunk {
        final long timestampNs;
        final short[] samples;
        CrawAudioChunk(long timestampNs, short[] samples) {
            this.timestampNs = timestampNs;
            this.samples = samples;
        }
    }
    private final java.util.concurrent.ConcurrentLinkedQueue<CrawAudioChunk> crawAudioChunks =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicInteger crawAudioBacklog = new AtomicInteger();
    // camera timestamp - System.nanoTime(); converts nanoTime-based audio
    // timestamps into the camera time domain. Long.MIN_VALUE until known.
    private volatile long crawCameraTimeOffsetNs = Long.MIN_VALUE;
    // First admitted frame timestamp; audio captured before it has no
    // matching video and is dropped so both timelines start together.
    private volatile long crawFirstFrameCameraTs = Long.MIN_VALUE;
    private volatile boolean crawAudioActive = false;
    private final AtomicInteger crawAudioEnqueued = new AtomicInteger();
    private final AtomicInteger crawAudioWritten = new AtomicInteger();
    private final AtomicInteger crawAudioDropped = new AtomicInteger();
    private volatile long crawTotalEncodedBytes;
    // Written and read only on the single writer thread.
    private long crawLastTimestamp = Long.MIN_VALUE;
    private long crawEncodedFrames, crawEncodeNsTotal, crawWriteNsTotal;

    public static class RawVideoStats {
        public final int pendingWrites;
        public final long elapsedMs;
        public final long estimatedBytes;
        public final long availableBytes;

        public RawVideoStats(int pendingWrites, long elapsedMs, long estimatedBytes, long availableBytes) {
            this.pendingWrites = pendingWrites;
            this.elapsedMs = elapsedMs;
            this.estimatedBytes = estimatedBytes;
            this.availableBytes = availableBytes;
        }
    }

    public RawVideoProcessor(ProcessingEventsListener processingEventsListener) {
        super(processingEventsListener);
    }

    @SuppressLint("DefaultLocale")
    public synchronized void videoStart(Path outputFolder, ParseExif.ExifData exifData,
                           CameraCharacteristics characteristics,
                           CaptureResult captureResult,
                           CaptureRequest captureRequest,
                           int cameraRotation,
                           ProcessingCallback callback) {
        isRecording = false;
        this.outputFolder = outputFolder;
        this.exifData = exifData;
        this.characteristics = characteristics;
        this.captureResult = captureResult;
        this.cameraRotation = cameraRotation;
        this.captureRequest = captureRequest;
        videoCounter = 0;
        fillParams = false;
        recordingStartMs = System.currentTimeMillis();
        frameWidth = 0;
        frameHeight = 0;
        availableBytesAtStart = 0;
        containerMode = PreferenceKeys.getRawVideoContainer();
        crawFailed = false;
        crawImu = null;
        try {
            StatFs statFs = new StatFs(outputFolder.getParent().toString());
            availableBytesAtStart = statFs.getAvailableBlocksLong() * statFs.getBlockSizeLong();
        } catch (Exception ignored) {}
        this.callback = callback;
        if (!isCrawMode()) {
            // Create output folder if not exists
            try {
                Files.createDirectories(outputFolder);
                if (PreferenceKeys.CONTAINER_DNG.equals(containerMode))
                    Files.createDirectories(outputFolder.resolve(".dng"));
            } catch (IOException e) {
                Log.d(TAG, "Failed to create output directory: " + outputFolder + ", error: " + Log.getStackTraceString(e));
            }
        }
        dngBuffers = new ByteBuffer[writeBufferSize];
        writeBufferCounter = 0;
        if (writeExecutor != null) {
            // Finish any stale tasks from an aborted session before the new
            // one starts, so they cannot touch this session's state.
            writeExecutor.shutdown();
            try {
                writeExecutor.awaitTermination(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        writeExecutor = Executors.newSingleThreadExecutor();
        if (isCrawMode()) {
            // Single self-contained file: audio and gyro are embedded into
            // the container, so there is no recording folder or FLAC sidecar.
            crawAudioChunks.clear();
            crawAudioBacklog.set(0);
            crawAudioEnqueued.set(0);
            crawAudioWritten.set(0);
            crawAudioDropped.set(0);
            crawCameraTimeOffsetNs = Long.MIN_VALUE;
            crawFirstFrameCameraTs = Long.MIN_VALUE;
            crawState.set(CRAW_INITIALIZING);
            crawAudioActive = rawAudioRecorder.start(this::enqueueCrawAudio);
            if (!crawAudioActive) {
                Log.w(TAG, "craw: microphone unavailable, recording without embedded audio");
            }
            initCrawState(outputFolder);
        } else {
            Thread th = new Thread(() -> {
                // Always record the rear (away-from-user) microphone
                rawAudioRecorder.start(
                        outputFolder.resolve("RAW_MIC.flac").toString());
            });
            th.start();
        }
        parameters = new Parameters();
        if (isCrawMode()) {
            crawMetadata = new CrawMetadata();
            crawImu = new CrawImuRecorder(PhotonCamera.getSettingsManagerStatic().getContext());
            crawImu.start();
        } else {
            PhotonCamera.getGyro().startVideoRecording(outputFolder, resolveFrameRate());
        }
        isRecording = true;
    }

    private void initCrawState(Path outputFolder) {
        // The requested folder name becomes the single output file
        // (.../VID_xxx -> .../VID_xxx.craw); a suffix disambiguates rapid
        // restarts within the same second, because SAF recreates existing
        // files, which would discard a previous recording.
        String extension = ".craw";
        Path destination = outputFolder;
        try {
            for (int suffix = 1; Files.exists(java.nio.file.Paths.get(destination.toString() + extension)); suffix++) {
                String name = outputFolder.getFileName().toString();
                destination = outputFolder.resolveSibling(name + "_" + suffix);
            }
        } catch (Exception ignored) {}
        crawPath = destination.toString() + extension;
        crawWriter = null;
        crawState.set(CRAW_INITIALIZING);
        crawTotalEncodedBytes = 0;
        crawLastTimestamp = Long.MIN_VALUE;
        crawEncodedFrames = 0;
        crawEncodeNsTotal = 0;
        crawWriteNsTotal = 0;
        synchronized (crawResults) {
            crawResults.clear();
        }
        crawSlots = new ByteBuffer[CRAW_SLOT_COUNT];
        crawFreeSlots.clear();
        for (int i = 0; i < CRAW_SLOT_COUNT; i++) {
            crawFreeSlots.add(i);
        }
        if (crawEncodeExecutor != null) {
            crawEncodeExecutor.shutdown();
        }
        crawEncodeExecutor = Executors.newFixedThreadPool(CRAW_ENCODER_THREADS);
        // Hold at most capacity - 2 camera Images open: each in-flight frame
        // pins one ImageReader buffer from when it is admitted until its
        // encode finishes, and the pool must stay circular.
        int capacity = 3;
        try {
            capacity = PhotonCamera.getCaptureController().getRawImageReaderMaxImages();
        } catch (Exception ignored) {}
        crawMaxInFlight = Math.max(1, capacity - 2);
        // Validate the Bayer layout without blocking the camera handler. The
        // actual file is opened by the writer after the first frame sets its geometry.
        writeExecutor.execute(() -> {
            try {
                crawCfa = CrawMetadata.cfa(characteristics);
                crawState.compareAndSet(CRAW_INITIALIZING, CRAW_WAITING_FOR_GEOMETRY);
            } catch (Throwable t) {
                Log.e(TAG, "craw open failed: " + Log.getStackTraceString(t));
                closeCrawWriter();
                crawState.compareAndSet(CRAW_INITIALIZING, CRAW_FAILED);
                processingEventsListener.onProcessingError(PhotonCamera.getAppContext().getString(
                        R.string.craw_initialization_failed, t.getLocalizedMessage()));
            }
        });
    }

    int shift = 0;
    private int dngFrameRate;

    private static byte bcd(int value) {
        return (byte) ((value / 10 << 4) | value % 10);
    }

    // Recording-relative non-drop SMPTE timecode for our 24/30/60 fps modes.
    static byte[] dngTimecode(int frame, int fps) {
        int seconds = frame / fps;
        int withinSecond = frame % fps;
        byte[] code = new byte[8];
        code[0] = bcd(fps == 60 ? withinSecond / 2 : withinSecond);
        code[1] = bcd(seconds % 60);
        if (fps == 60 && (withinSecond & 1) != 0) code[1] |= (byte) 0x80;
        code[2] = bcd(seconds / 60 % 60);
        code[3] = bcd(seconds / 3600 % 24);
        return code;
    }
    /** Takes ownership even for idle, dropped and failed frames. */
    public synchronized void videoCycle(Frame frame) {
        boolean handedOff = false;
        try {
            // Mode changes can route queued camera images here before a recording starts.
            if (!isRecording) return;
            if (isCrawMode()) {
                Integer slot = acquireCrawSlot(frame.image());
                if (slot != null) {
                    handedOff = true;
                    submitCrawFrame(frame, slot);
                }
            } else {
                videoCycleDng(frame.image());
            }
        } finally {
            if (!handedOff) frame.close();
        }
        videoCounter++;
        processingEventsListener.onProcessingChanged(buildStats());
    }

    @SuppressLint("DefaultLocale")
    private void videoCycleDng(Image image) {
        int format = image.getFormat();
        int startCounter = videoCounter;

        if(!fillParams){
            // Sync gyroflow timestamps to this first camera frame.
            PhotonCamera.getGyro().syncFirstFrame(image.getTimestamp());
            Log.d(TAG, "videoCycle: " + this + " " + image + " " + startCounter);
            int width = image.getWidth();
            int height = image.getHeight();
            shift = 0;
            if(format == ImageFormat.RAW_SENSOR){
                // Crop to 16:9
                if(PreferenceKeys.isRawVideoCrop169()) {
                    height = Math.min(image.getHeight(), width * 9 / 16);
                    if (ImageSaver.SETTINGS.cropType) {
                        shift = 0;
                    } else {
                        shift = (image.getHeight() - height) / 2;
                        shift -= shift % 2;
                    }
                    shift *= image.getPlanes()[0].getRowStride();
                } else {
                    height = image.getHeight();
                }
            }
            frameWidth = width;
            frameHeight = height;

            parameters.rawSize = new Point(width, height);
            parameters.FillConstParameters(characteristics, parameters.rawSize);
            parameters.FillDynamicParameters(captureResult, captureRequest, 100);
            parameters.cameraRotation = this.cameraRotation;
            ParseExif.syncWithParameters(exifData, parameters);
            fillParams = true;
            dngCreator = new DngCreator();
            dngCreator.setParameters(parameters);
            dngCreator.setBinning(PreferenceKeys.isRawVideoDownscale4x());
            dngFrameRate = (int) resolveFrameRate();
            dngCreator.setFrameRate(dngFrameRate);
            dngCreator.setTimeCode(dngTimecode(0, dngFrameRate));
            dngCreator.setCompression(false);
            if (PreferenceKeys.CONTAINER_ZIP.equals(containerMode)) {
                String archivePath = outputFolder.resolve("dng.zip").toString();
                int archiveFd = SimpleStorageHelper.openFdForWrite(archivePath);
                if (archiveFd >= 0) {
                    dngCreator.openArchiveByFd(archiveFd);
                } else {
                    dngCreator.openArchive(archivePath);
                }
            }
            dngCreator.setBitsPerSample(10);
            ByteBuffer first = image.getPlanes()[0].getBuffer().duplicate();
            first.position(shift);
            dngBuffers[0] = dngCreator.dngBuffer(first.slice(), width, height,
                    image.getPlanes()[0].getRowStride(), format == ImageFormat.RAW10);
            for (int i = 1; i < writeBufferSize; i++) {
                dngBuffers[i] = ByteBuffer.allocateDirect(dngBuffers[0].capacity());
                dngBuffers[i].put(dngBuffers[0].duplicate()).rewind();
            }
            ByteBuffer firstPlane = image.getPlanes()[0].getBuffer();
            int rawBufferCapacity = firstPlane.remaining();
            rawBuffers = new ByteBuffer[writeBufferSize];
            for (int i = 0; i < writeBufferSize; i++) {
                rawBuffers[i] = ByteBuffer.allocateDirect(rawBufferCapacity);
            }
            Log.d(TAG, "DNG buffer allocated, size: " + dngBuffers[0].capacity());
        } else {
            if (writeExecutor == null || dngBuffers[0] == null || rawBuffers == null) {
                return;
            }
            if (pendingWrites.get() >= writeBufferSize) {
                Log.d(TAG, "Dropped frame");
                return;
            }
            final int slot = writeBufferCounter % writeBufferSize;
            @SuppressLint("DefaultLocale")
            String path = outputFolder.resolve(String.format(".dng/RAW_%05d.dng", startCounter)).toString();
            if (PreferenceKeys.CONTAINER_ZIP.equals(containerMode)) {
                path = String.format("RAW_%05d.dng", startCounter);
            }
            ByteBuffer rawSlot = rawBuffers[slot];
            ByteBuffer planeBuffer = image.getPlanes()[0].getBuffer();
            planeBuffer.rewind();
            rawSlot.clear();
            rawSlot.put(planeBuffer);
            rawSlot.flip();
            pendingWrites.incrementAndGet();
            final String selectedPath = path;
            writeExecutor.execute(() -> {
                try {
                    if (fillParams && dngCreator != null) {
                        dngCreator.writeFile(dngBuffers[slot], rawBuffers[slot], selectedPath, shift,
                                dngTimecode(startCounter, dngFrameRate));
                    }
                } finally {
                    pendingWrites.decrementAndGet();
                }
            });
            writeBufferCounter++;
        }
    }

    /**
     * CRAW path. Data flow: the camera Image plane is encoded in
     * place (zero copy) by one of the parallel encoders, and the Image is
     * closed the moment encoding finishes - before any disk IO - so the
     * ImageReader pool keeps circulating and frame admission is never gated
     * on storage speed. Encoded frames land in pooled scratch slots which a
     * single ordered writer appends to the container.
     * The writer opens the container on its first successful encode, after
     * capture geometry is known, and never reopens it after a failure.
     */
    private Integer acquireCrawSlot(Image image) {
        if (writeExecutor == null || crawEncodeExecutor == null) {
            return null;
        }
        int state = crawState.get();
        if (state == CRAW_INITIALIZING) {
            // Keep the ImageReader circulating until the writer validates the CFA.
            return null;
        }
        if (state == CRAW_WAITING_FOR_GEOMETRY && crawState.compareAndSet(CRAW_WAITING_FOR_GEOMETRY, CRAW_READY)) {
            // Resolve geometry and anchor the camera, IMU, and audio timelines
            // before queuing the first frame.
            try {
                computeCrawGeometry(image);
                crawMetadata.setGeometry(characteristics, crawWidth, crawHeight,
                        crawCropTop, crawCropHeight);
                long monotonic = System.nanoTime();
                long realtime = android.os.SystemClock.elapsedRealtimeNanos();
                Integer source = characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
                boolean sharedClock = source != null
                        && source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
                crawSensorTimeOffsetNs = sharedClock ? 0 : image.getTimestamp() - realtime;
                crawCameraTimeOffsetNs = sharedClock
                        ? realtime - monotonic : image.getTimestamp() - monotonic;
                crawFirstFrameCameraTs = image.getTimestamp();
            } catch (Throwable t) {
                Log.e(TAG, "craw geometry failed: " + Log.getStackTraceString(t));
                crawState.set(CRAW_FAILED);
                processingEventsListener.onProcessingError(PhotonCamera.getAppContext().getString(
                        R.string.craw_geometry_failed, t.getLocalizedMessage()));
                return null;
            }
            state = CRAW_READY;
        }
        if (state != CRAW_READY) {
            // FAILED/ENDED: late callbacks after stop; never re-open the file.
            return null;
        }
        // Steady-state admission: bounded by held Images (reader capacity - 2)
        // and by free encoded slots (write backlog).
        if (crawHeldImages.get() >= crawMaxInFlight || crawFreeSlots.isEmpty()) {
            Log.d(TAG, "craw dropped frame");
            return null;
        }
        final Integer slot = crawFreeSlots.poll();
        if (slot == null) {
            return null;
        }
        if (crawHeldImages.incrementAndGet() > crawMaxInFlight) {
            crawHeldImages.decrementAndGet();
            crawFreeSlots.add(slot);
            return null;
        }
        return slot;
    }

    private record EncodedFrame(int length, long durationNs, CrawWriter.Preview preview) {}

    private EncodedFrame encodeCrawFrame(Frame frame, int slot, long frameTs) {
        try (frame) {
            long encodeStart = System.nanoTime();
            CrawWriter.Preview preview = null;
            if (frameTs == crawFirstFrameCameraTs) {
                // Don't hold the Image waiting for a late result or consume the writer's metadata.
                CaptureResult first;
                synchronized (crawResults) { first = crawResults.getOrDefault(frameTs, captureResult); }
                preview = crawMetadata.videoPreview(characteristics, first, captureResult, crawRaw10, cameraRotation);
            }
            ByteBuffer buffer = crawSlots[slot];
            if (buffer == null) {
                buffer = ByteBuffer.allocateDirect(crawSlotCapacity);
                crawSlots[slot] = buffer;
            }
            ByteBuffer plane = frame.image().getPlanes()[0].getBuffer();
            int length = CrawWriter.encode(plane, crawWidth, crawHeight, crawStride,
                    crawRaw10, crawCropTop, crawCropHeight, crawBin, crawCfa, crawCodec(), buffer, preview);
            return new EncodedFrame(length, System.nanoTime() - encodeStart, preview);
        } catch (IOException e) {
            throw new CompletionException(e);
        } finally {
            crawHeldImages.decrementAndGet();
        }
    }

    private void releaseCrawSlot(int slot) {
        crawFreeSlots.add(slot);
        pendingWrites.decrementAndGet();
    }

    private void submitCrawFrame(Frame frame, int slot) {
        pendingWrites.incrementAndGet();
        final long frameTs;
        final CompletableFuture<EncodedFrame> encoded;
        try {
            frameTs = frame.image().getTimestamp();
            encoded = CompletableFuture.supplyAsync(() -> encodeCrawFrame(frame, slot, frameTs), crawEncodeExecutor);
        } catch (RuntimeException | Error e) {
            crawHeldImages.decrementAndGet();
            releaseCrawSlot(slot);
            frame.close();
            throw e;
        }
        // Once submitted, only the encoder can release the camera frame.
        boolean writerAccepted = false;
        try {
            writeExecutor.execute(() -> {
                try {
                    final EncodedFrame result = encoded.join();
                    final int length = result.length();
                    // All container timestamps are relative to the first
                    // frame: long-uptime devices produce sensor timestamps
                    // whose millisecond value overflows 32-bit math in some
                    // readers, breaking audio sync entirely.
                    long ts = frameTs - crawFirstFrameCameraTs;
                    if (ts < 0) ts = 0;
                    if (ts <= crawLastTimestamp) {
                        ts = crawLastTimestamp + 1; // container requires strictly increasing
                    }
                    crawLastTimestamp = ts;
                    if (crawFailed) return;
                    if (crawWriter == null) {
                        String cameraId = PhotonCamera.getSettings().mCameraID;
                        crawDefects = CrawDefects.video(characteristics, cameraId, crawWidth, crawHeight,
                                frameWidth, frameHeight, crawCropTop, crawBin, crawCfa);
                        var meta = CrawMetadata.container(characteristics, captureResult, cameraId,
                                frameWidth, frameHeight, crawWidth, crawHeight, crawCropTop, crawCropHeight,
                                crawRaw10, crawBin, crawCodec(), cameraRotation, (int) resolveFrameRate(),
                                crawAudioActive ? rawAudioRecorder.getChannels() : 0,
                                rawAudioRecorder.getSampleRate(), crawFirstFrameCameraTs, crawSensorTimeOffsetNs);
                        var sensitivity = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
                        CrawNoiseModel.writeVideo(meta.getJSONObject("sensor"), DynamicNoiseStore.dynamicNoiseStore,
                                cameraId, crawWidth, crawHeight, crawBin, sensitivity == null ? 0 : sensitivity.getLower());
                        crawWriter = CrawWriter.open(crawPath, meta.toString(),
                                rawAudioRecorder.getChannels(), rawAudioRecorder.getSampleRate());
                        if (result.preview() != null) crawWriter.writePreview(result.preview(), ts);
                    }
                    CaptureResult matched = takeExactResult(frameTs);
                    var frameInfo = crawMetadata.frameObject(matched, frameTs, crawFirstFrameCameraTs, cameraRotation, crawWriter);
                    crawDefects.writeFrame(frameInfo, matched);
                    String frameMetadata = frameInfo.toString();
                    drainCrawImu();
                    drainCrawAudio();
                    long writeStart = System.nanoTime();
                    crawWriter.writeFrame(crawSlots[slot], length, ts, frameMetadata);
                    long writeNs = System.nanoTime() - writeStart;
                    crawTotalEncodedBytes += length;
                    crawEncodedFrames++;
                    crawEncodeNsTotal += result.durationNs();
                    crawWriteNsTotal += writeNs;
                    Log.d(TAG, "craw frame ts=" + ts + " encoded=" + length
                            + "B encode=" + result.durationNs() / 1_000_000.0 + "ms"
                            + " write=" + writeNs / 1_000_000.0 + "ms"
                            + " avgEncode=" + crawEncodeNsTotal / 1_000_000.0 / Math.max(1, crawEncodedFrames) + "ms"
                            + " avgWrite=" + crawWriteNsTotal / 1_000_000.0 / Math.max(1, crawEncodedFrames) + "ms"
                            + " total=" + crawTotalEncodedBytes + "B writerFrames=" + crawWriter.frameCount());
                } catch (Throwable t) {
                    // Never reopen/truncate a partially written take. Pending
                    // tasks still wait for encodes so each slot is returned safely.
                    Log.e(TAG, "CRAW container write failed: " + Log.getStackTraceString(t));
                    crawFailed = true;
                    crawState.set(CRAW_FAILED);
                    processingEventsListener.onProcessingError(PhotonCamera.getAppContext().getString(
                            R.string.craw_recording_failed, t.getLocalizedMessage()));
                } finally {
                    releaseCrawSlot(slot);
                }
            });
            writerAccepted = true;
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // The encoder may still be writing to the slot.
        } finally {
            if (!writerAccepted) encoded.whenComplete((result, error) -> releaseCrawSlot(slot));
        }
    }

    /**
     * Resolves the output geometry for one recording from the first frame.
     * The encoder needs even dimensions (multiples of four before binning),
     * an even crop offset to preserve the Bayer phase, and width % 4 for RAW10.
     */
    private void computeCrawGeometry(Image image) {
        if (image.getFormat() != ImageFormat.RAW10
                && image.getFormat() != ImageFormat.RAW_SENSOR)
            throw new IllegalArgumentException("Unsupported CRAW camera pixel format");
        Image.Plane plane = image.getPlanes()[0];
        crawStride = plane.getRowStride();
        crawRaw10 = image.getFormat() == ImageFormat.RAW10;
        int imageHeight = image.getHeight();
        int width;
        if (crawRaw10) {
            width = crawStride * 8 / 10; // include padding pixels, same as the DNG path
        } else {
            width = crawStride / plane.getPixelStride();
        }
        // The last row may omit stride padding, so never claim more width than
        // the plane buffer actually holds.
        long lastRowBytes = plane.getBuffer().remaining() - (long) (imageHeight - 1) * crawStride;
        if (lastRowBytes > 0) {
            int maxWidth = crawRaw10 ? (int) (lastRowBytes * 4 / 5)
                                      : (int) (lastRowBytes / plane.getPixelStride());
            if (width > maxWidth) {
                width = maxWidth;
            }
        }
        width = Math.min(width, image.getWidth());
        width -= width % (crawRaw10 ? 4 : 2); // even width keeps the Bayer column phase
        int cropHeight;
        int cropTop = 0;
        if (PreferenceKeys.isRawVideoCrop169()) {
            cropHeight = width * 9 / 16;
            if (!ImageSaver.SETTINGS.cropType) {
                cropTop = (imageHeight - cropHeight) / 2;
                cropTop -= cropTop % 2; // even rows keep the Bayer phase
            }
        } else {
            cropHeight = imageHeight;
        }
        crawBin = PreferenceKeys.isRawVideoDownscale4x();
        if (crawBin && width % 4 != 0) {
            width -= width % 4;
        }
        int alignment = crawBin ? 4 : 2;
        cropHeight -= cropHeight % alignment;
        if (cropHeight <= 0 || cropTop > imageHeight - cropHeight) {
            // Degenerate geometry - fall back to a full, un-binned frame.
            cropTop = 0;
            cropHeight = imageHeight - imageHeight % 2;
            crawBin = false;
        }
        crawWidth = width;
        crawHeight = imageHeight;
        crawCropTop = cropTop;
        crawCropHeight = cropHeight;
        frameWidth = crawBin ? width / 2 : width;
        frameHeight = crawBin ? cropHeight / 2 : cropHeight;
        // Worst-case encoded size: 16-bit literal payload (2 bytes/sample over
        // the 64-column-padded width) plus both metadata streams and headers.
        long pixels = ((frameWidth + 63) / 64 * 64) * (long) frameHeight;
        crawSlotCapacity = (int) Math.min(Integer.MAX_VALUE - 4096, pixels * 2 + pixels / 8 + 4096);
    }

    /** Buffers a capture result for the per-frame metadata of a future frame. */
    public void videoCaptureResult(CaptureResult result) {
        Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
        if (timestamp == null) return;
        synchronized (crawResults) {
            crawResults.put(timestamp, result);
            crawResults.notifyAll();
            while (crawResults.size() > 128) {
                crawResults.pollFirstEntry();
            }
        }
    }

    private CaptureResult takeExactResult(long timestampNs) {
        synchronized (crawResults) {
            // Image/result callbacks can arrive in either order. Image is already released here.
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
            while (!crawResults.containsKey(timestampNs)) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                try { TimeUnit.NANOSECONDS.timedWait(crawResults, remaining); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            }
            return crawResults.remove(timestampNs);
        }
    }

    private void drainCrawImu() throws IOException {
        if (crawImu != null && crawWriter != null
                && crawFirstFrameCameraTs != Long.MIN_VALUE) {
            crawImu.drain(crawWriter, crawFirstFrameCameraTs, crawSensorTimeOffsetNs);
        }
    }

    /** PcmSink target; called on the audio thread. Bounds the backlog. */
    private void enqueueCrawAudio(long timestampNs, short[] samples, int channels) {
        if (crawState.get() == CRAW_ENDED) return;
        if (crawAudioBacklog.incrementAndGet() > CRAW_MAX_AUDIO_CHUNKS) {
            crawAudioBacklog.decrementAndGet();
            crawAudioDropped.incrementAndGet();
            return;
        }
        crawAudioEnqueued.incrementAndGet();
        crawAudioChunks.add(new CrawAudioChunk(timestampNs, samples));
    }

    /** Writer thread only. Appends queued audio chunks to the container. */
    private void drainCrawAudio() throws IOException {
        CrawAudioChunk chunk;
        while (crawWriter != null && (chunk = crawAudioChunks.poll()) != null) {
            crawAudioBacklog.decrementAndGet();
            long cameraTs = toCrawCameraTime(chunk.timestampNs) - crawFirstFrameCameraTs;
            short[] audio = chunk.samples;
            if (cameraTs < 0) {
                int channels = rawAudioRecorder.getChannels();
                long skipFrames = (-cameraTs * rawAudioRecorder.getSampleRate() + 999_999_999L) / 1_000_000_000L;
                if (skipFrames >= audio.length / channels) {
                    crawAudioDropped.incrementAndGet();
                    continue;
                }
                audio = java.util.Arrays.copyOfRange(audio, (int) skipFrames * channels, audio.length);
                cameraTs += skipFrames * 1_000_000_000L / rawAudioRecorder.getSampleRate();
            }
            try {
                crawWriter.writeAudio(audio, cameraTs);
                crawAudioWritten.incrementAndGet();
            } catch (Throwable t) {
                Log.e(TAG, "craw audio write failed: " + Log.getStackTraceString(t));
                throw new IOException("CRAW audio write failed", t);
            }
        }
    }

    private long toCrawCameraTime(long monotonicTimestampNs) {
        long offset = crawCameraTimeOffsetNs;
        return offset == Long.MIN_VALUE ? monotonicTimestampNs : monotonicTimestampNs + offset;
    }

    private void closeCrawWriter() {
        if (crawWriter != null) {
            try {
                crawWriter.close();
            } catch (IOException e) {
                Log.e(TAG, "craw finalize failed: " + Log.getStackTraceString(e));
                processingEventsListener.onProcessingError(PhotonCamera.getAppContext().getString(
                        R.string.craw_finalize_failed, e.getLocalizedMessage()));
            }
            crawWriter = null;
        }
    }

    private RawVideoStats buildStats() {
        long elapsedMs = System.currentTimeMillis() - recordingStartMs;
        long bytesPerFrame = (long) frameWidth * frameHeight * BITS_PER_SAMPLE / 8;
        long estimatedBytes = isCrawMode() ? crawTotalEncodedBytes : bytesPerFrame * videoCounter;
        return new RawVideoStats(pendingWrites.get(), elapsedMs, estimatedBytes, availableBytesAtStart);
    }

    private double resolveFrameRate() {
        switch (PreferenceKeys.getCurrentLensVideoFpsMode()) {
            case 1: return 24.0;
            case 2: return 30.0;
            case 3: return 60.0;
            default: return 30.0; // auto
        }
    }

    private void processVideo() {

    }

    private static void awaitTermination(ExecutorService executor) {
        if (executor == null) return;
        boolean interrupted = false;
        for (;;) {
            try { if (executor.awaitTermination(1, TimeUnit.SECONDS)) break; }
            catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    public synchronized void videoEnd() {
        isRecording = false;

        // Stop the sensors and microphone first so no samples arrive later.
        if (isCrawMode()) {
            if (crawImu != null) crawImu.stop();
        } else {
            PhotonCamera.getGyro().stopVideoRecording();
        }
        rawAudioRecorder.stop();
        // Terminal state FIRST after the streams: late frames arriving after
        // this point are closed instead of re-opening the file.
        crawState.set(CRAW_ENDED);
        ExecutorService encodeExecutor = crawEncodeExecutor;
        crawEncodeExecutor = null;
        if (encodeExecutor != null) {
            encodeExecutor.shutdown(); // queued encodes keep running; write tasks wait on them
        }
        ExecutorService executor = writeExecutor;
        writeExecutor = null;
        if (executor != null) {
            if (isCrawMode()) {
                try {
                    // All container writes stay on the writer thread: drain
                    // the remaining audio and finalize.
                    executor.execute(() -> {
                        try {
                            drainCrawAudio();
                            drainCrawImu();
                        } catch (Throwable t) {
                            Log.e(TAG, "craw final stream write failed: " + Log.getStackTraceString(t));
                        } finally {
                            closeCrawWriter();
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    closeCrawWriter();
                }
            }
            // Drain pending frames before finalizing the archive/container.
            executor.shutdown();
        }
        // A rejected write has no writer task waiting for its encoder. Drain both
        // pools before releasing slots or allowing the next recording to start.
        awaitTermination(encodeExecutor);
        awaitTermination(executor);
        if (dngCreator != null) {
            dngCreator.close();
            dngCreator = null;
            dngBuffers = null;
            rawBuffers = null;
        }
        if (crawEncodedFrames > 0) {
            Log.d(TAG, "craw summary: frames=" + crawEncodedFrames
                    + " avgEncode=" + crawEncodeNsTotal / 1e6 / crawEncodedFrames + "ms"
                    + " avgWrite=" + crawWriteNsTotal / 1e6 / crawEncodedFrames + "ms"
                    + " bytes=" + crawTotalEncodedBytes
                    + " audioActive=" + crawAudioActive
                    + " audioCh=" + rawAudioRecorder.getChannels()
                    + " audioEnqueued=" + crawAudioEnqueued.get()
                    + " audioWritten=" + crawAudioWritten.get()
                    + " audioDropped=" + crawAudioDropped.get());
        }
        if (crawWriter != null) {
            closeCrawWriter(); // fallback if the writer executor was gone
        }
        crawSlots = null;
        crawFreeSlots.clear();
        crawAudioChunks.clear();
        crawAudioBacklog.set(0);
        crawImu = null;
        crawMetadata = null;
        crawDefects = null;
    }
}
