package com.particlesdevs.photoncamera.processing;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.media.Image;

import com.particlesdevs.photoncamera.api.CameraMode;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CameraImageReader.Frame;
import com.particlesdevs.photoncamera.capture.ZoomController;
import com.particlesdevs.photoncamera.control.GyroBurst;
import com.particlesdevs.photoncamera.processing.processor.HdrxProcessor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** One merge's owned frames and matching capture metadata, independent of the ImageReader. */
public final class RawBurst implements AutoCloseable {
    private static final ExecutorService COPY_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "RawBurstCopy");
        t.setDaemon(true);
        return t;
    });

    private final CameraCharacteristics characteristics;
    private final int imageFormat;
    private final CameraMode mode;
    private final int rawSaver;
    final CaptureResult result;
    final CaptureRequest request;
    final int rotation;
    public final ArrayList<ImageFrame> frames = new ArrayList<>();
    public final ArrayList<GyroBurst> motion;
    public final HashMap<Long, Double> exposures;

    RawBurst(CameraCharacteristics characteristics, CaptureResult result, CaptureRequest request,
             int rotation, int imageFormat, CameraMode mode, int rawSaver,
             ArrayList<GyroBurst> motion, HashMap<Long, Double> exposures) {
        this.characteristics = characteristics;
        this.result = result;
        this.request = request;
        this.rotation = rotation;
        this.imageFormat = imageFormat;
        this.mode = mode;
        this.rawSaver = rawSaver;
        this.motion = motion;
        this.exposures = exposures;
    }

    /** Copy the newest requested images in parallel, retaining their original order. */
    public void copyImages(List<Frame> images, int limit, ZoomController zoom) {
        int skip = limit > 0 ? Math.max(0, images.size() - limit) : 0;
        for (int i = 0; i < skip; i++) images.get(i).close();
        int count = images.size() - skip;
        if (count == 0) return;
        Image first = images.get(skip).image();
        ZoomController.CropRegion crop = zoom.isZoomed()
                ? zoom.computeCropRegion(first.getWidth(), first.getHeight()) : null;
        boolean binning = PhotonCamera.getSettings().binning;
        List<Future<ImageFrame>> copies = new ArrayList<>(count);
        try {
            for (int i = skip; i < images.size(); i++) {
                Frame frame = images.get(i);
                copies.add(COPY_POOL.submit(() -> {
                    try (frame) {
                        Image image = frame.image();
                        int white = count > 1 ? ImageFrame.burstWhiteLevel(image.getFormat()) : 0;
                        return RawFrameCopier.copy(image, crop, binning, true, white);
                    }
                }));
            }
        } finally {
            // Even a partial submission must join before queue cleanup closes all handles.
            collectCopies(copies);
        }
    }

    // Wait for every reader even on failure so the caller can safely release all sources.
    void collectCopies(List<Future<ImageFrame>> copies) {
        Throwable failure = null;
        boolean interrupted = false;
        for (Future<ImageFrame> copy : copies) {
            for (;;) {
                try {
                    ImageFrame frame = copy.get();
                    if (frame != null) frames.add(frame);
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    if (failure == null) failure = e.getCause();
                    break;
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        if (failure != null) throw new IllegalStateException("RAW frame copy failed", failure);
    }

    public long retainedBytes() {
        long bytes = 0;
        for (ImageFrame frame : frames) bytes += frame.buffer.capacity();
        return bytes;
    }

    void save(SaverImplementation saver, Path dng, Path image, ParseExif.ExifData exif) {
        HdrxProcessor processor = new HdrxProcessor(saver.processingEventsListener);
        processor.configure(rawSaver, mode);
        processor.start(dng, image, exif, motion, frames, exposures, imageFormat, rotation,
                characteristics, result, request, saver.processingCallback);
    }

    @Override public void close() {
        // The synchronous merge normally consumes these. Cover early failures too.
        for (ImageFrame frame : frames) frame.close();
        frames.clear();
    }
}
