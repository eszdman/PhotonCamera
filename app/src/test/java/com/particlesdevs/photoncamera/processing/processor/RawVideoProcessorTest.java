package com.particlesdevs.photoncamera.processing.processor;

import android.media.Image;
import android.media.ImageReader;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.capture.CameraImageReader;
import com.particlesdevs.photoncamera.capture.CameraImageReader.Frame;
import com.particlesdevs.photoncamera.processing.ProcessingEventsListener;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;

import org.junit.BeforeClass;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class RawVideoProcessorTest {
    // Exercise the real admission path without constructing the native audio recorder.
    private final RawVideoProcessor processor = mock(RawVideoProcessor.class, CALLS_REAL_METHODS);
    private final ImageReader reader = mock(ImageReader.class);
    private final Image image = mock(Image.class);
    private final ExecutorService encoder = mock(ExecutorService.class);
    private final ExecutorService writer = mock(ExecutorService.class);
    private final AtomicInteger held = new AtomicInteger();
    private final AtomicInteger pending = new AtomicInteger();
    private final ConcurrentLinkedQueue<Integer> free = new ConcurrentLinkedQueue<>();

    @BeforeClass
    public static void initializeResourceBackedKeys() {
        try (var camera = mockStatic(PhotonCamera.class)) {
            camera.when(() -> PhotonCamera.getStringStatic(anyInt()))
                    .thenAnswer(call -> "key_" + call.getArgument(0));
            PreferenceKeys.isCrawContainer(PreferenceKeys.CONTAINER_CRAW_LIVE);
        }
    }

    private Frame acquireAndRetire() {
        when(reader.acquireNextImage()).thenReturn(image);
        CameraImageReader source = new CameraImageReader(reader);
        Frame frame = source.acquire();
        source.close();
        return frame;
    }

    private void set(String name, Object value) throws ReflectiveOperationException {
        Field field = RawVideoProcessor.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(processor, value);
    }

    private void readyCraw() throws ReflectiveOperationException {
        set("isRecording", true);
        set("containerMode", PreferenceKeys.CONTAINER_CRAW_LIVE);
        set("crawState", new AtomicInteger(2)); // CRAW_READY
        set("crawMaxInFlight", 1);
        set("crawHeldImages", held);
        set("pendingWrites", pending);
        free.add(0);
        set("crawFreeSlots", free);
        set("crawSlots", new ByteBuffer[]{ByteBuffer.allocate(4)});
        set("crawEncodeExecutor", encoder);
        set("writeExecutor", writer);
        Field listener = ProcessorBase.class.getDeclaredField("processingEventsListener");
        listener.setAccessible(true);
        listener.set(processor, mock(ProcessingEventsListener.class));
        when(image.getTimestamp()).thenReturn(1L);
    }

    @Test
    public void frameBeforeRecordingIsClosedWithoutReadingOrCountingIt() {
        int count = RawVideoProcessor.videoCounter;
        processor.videoCycle(acquireAndRetire());
        verify(image).close();
        verifyNoMoreInteractions(image);
        verify(reader).close();
        assertEquals(count, RawVideoProcessor.videoCounter);
    }

    @Test
    public void dngFailureStillReleasesFrame() throws ReflectiveOperationException {
        set("isRecording", true);
        set("containerMode", PreferenceKeys.CONTAINER_DNG);
        when(image.getFormat()).thenThrow(IllegalStateException.class);
        assertThrows(IllegalStateException.class, () -> processor.videoCycle(acquireAndRetire()));
        verify(image).close();
        verify(reader).close();
    }

    @Test
    public void rejectedEncodeReleasesFrameAndSlotImmediately() throws ReflectiveOperationException {
        readyCraw();
        doThrow(RejectedExecutionException.class).when(encoder).execute(any());
        assertThrows(RejectedExecutionException.class, () -> processor.videoCycle(acquireAndRetire()));
        verifyNoInteractions(writer);
        assertReleased();
    }

    @Test
    public void rejectedWriteLeavesFrameAndSlotWithEncoderUntilItFinishes() throws ReflectiveOperationException {
        readyCraw();
        doThrow(RejectedExecutionException.class).when(writer).execute(any());
        // Stop at plane access rather than requiring the host to load the native codec.
        when(image.getPlanes()).thenThrow(IllegalStateException.class);
        int count = RawVideoProcessor.videoCounter;
        try {
            processor.videoCycle(acquireAndRetire());
        } finally {
            RawVideoProcessor.videoCounter = count;
        }
        verify(writer).execute(any());
        verify(image, never()).close();
        verify(reader, never()).close();
        assertEquals(1, held.get());
        assertEquals(1, pending.get());
        assertTrue(free.isEmpty());

        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(encoder).execute(task.capture());
        task.getValue().run();
        verify(image).getPlanes();
        assertReleased();
    }

    private void assertReleased() {
        verify(image).close();
        verify(reader).close();
        assertEquals(0, held.get());
        assertEquals(0, pending.get());
        assertEquals(Integer.valueOf(0), free.poll());
        assertTrue(free.isEmpty());
    }
}
