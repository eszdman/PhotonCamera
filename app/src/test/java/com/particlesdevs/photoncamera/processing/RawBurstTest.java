package com.particlesdevs.photoncamera.processing;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;

import com.particlesdevs.photoncamera.api.CameraMode;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.processing.processor.HdrxProcessor;

import org.junit.Test;
import org.mockito.MockedConstruction;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class RawBurstTest {
    private final CameraCharacteristics characteristics = mock(CameraCharacteristics.class);
    private final CaptureResult result = mock(CaptureResult.class);
    private final CaptureRequest request = mock(CaptureRequest.class);

    private RawBurst burst(CameraMode mode) {
        return new RawBurst(characteristics, result, request, 90, ImageFormat.RAW_SENSOR,
                mode, 2, new ArrayList<>(), new HashMap<>());
    }

    @Test public void bothModesSubmitTheirOwnFramesAndMetadataToHdrx() {
        SaverImplementation saver = new SaverImplementation(mock(ProcessingEventsListener.class));
        Path dng = mock(Path.class), image = mock(Path.class);
        ParseExif.ExifData exif = mock(ParseExif.ExifData.class);
        for (CameraMode mode : Arrays.asList(CameraMode.PHOTO, CameraMode.MOTION)) {
            try (RawBurst burst = burst(mode);
                 MockedConstruction<HdrxProcessor> processors = mockConstruction(HdrxProcessor.class)) {
                burst.frames.add(mock(ImageFrame.class));
                burst.exposures.put(123L, 1.5);
                burst.save(saver, dng, image, exif);
                HdrxProcessor processor = processors.constructed().get(0);
                verify(processor).configure(2, mode);
                verify(processor).start(eq(dng), eq(image), eq(exif), same(burst.motion),
                        same(burst.frames), same(burst.exposures), eq(ImageFormat.RAW_SENSOR), eq(90),
                        eq(characteristics), eq(result), eq(request), same(saver.processingCallback));
            }
        }
    }

    @Test public void failedCopyStillCollectsAndReleasesOtherFramesInOrder() {
        ImageFrame first = mock(ImageFrame.class), last = mock(ImageFrame.class);
        first.buffer = ByteBuffer.allocate(4);
        last.buffer = ByteBuffer.allocate(8);
        CompletableFuture<ImageFrame> failed = new CompletableFuture<>();
        RuntimeException error = new IllegalStateException("copy failed");
        failed.completeExceptionally(error);
        try (RawBurst burst = burst(CameraMode.MOTION)) {
            IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                    burst.collectCopies(Arrays.asList(completedFuture(first), failed,
                            completedFuture(null), completedFuture(last))));
            assertSame(error, thrown.getCause());
            assertEquals(Arrays.asList(first, last), burst.frames);
            assertEquals(12, burst.retainedBytes());
        }
        verify(first).close();
        verify(last).close();
    }
}
