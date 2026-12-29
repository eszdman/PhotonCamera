package com.particlesdevs.photoncamera.capture;

import android.media.Image;
import android.media.ImageReader;

import org.junit.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class CameraImageReaderTest {
    private final ImageReader reader = mock(ImageReader.class);
    private final CameraImageReader source = new CameraImageReader(reader);

    @Test public void retirementRejectsCallbacksAndFinalOwnerClosesReaderExactlyOnce() {
        Image a = mock(Image.class), b = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(a, b);
        CameraImageReader.Frame first = source.acquire(), second = source.acquire();
        source.retire();
        assertNull(source.acquire());
        source.close();
        second.close();
        second.close();
        verify(reader, never()).close();
        assertSame(a, first.image());
        first.close();
        first.close();
        source.close();
        verify(reader, times(2)).acquireNextImage();
        verify(b).close();
        InOrder order = inOrder(a, reader);
        order.verify(a).close();
        order.verify(reader).close();
        verify(reader).close();
    }

    @Test public void emptyOrSaturatedReaderDoesNotAccumulateOwners() {
        when(reader.acquireNextImage()).thenReturn(null).thenThrow(new IllegalStateException("maxImages"));
        assertNull(source.acquire());
        assertNull(source.acquire());
        source.close();
        assertNull(source.acquire());
        verify(reader).close();
    }

    @Test public void concurrentCloseWaitsForImageReleaseWithoutBlockingTeardown() throws Exception {
        Image image = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(image);
        CameraImageReader.Frame frame = source.acquire();
        CountDownLatch releasing = new CountDownLatch(1), resume = new CountDownLatch(1);
        doAnswer(call -> {
            releasing.countDown();
            assertTrue(resume.await(5, TimeUnit.SECONDS));
            return null;
        }).when(image).close();
        FutureTask<Void> worker = new FutureTask<>(frame::close, null);
        new Thread(worker).start();
        try {
            assertTrue(releasing.await(5, TimeUnit.SECONDS));
            source.close();
            verify(reader, never()).close();
        } finally {
            resume.countDown();
        }
        worker.get(5, TimeUnit.SECONDS);
        verify(reader).close();
    }

    @Test public void rejectedBurstReleasesAllFramesAndReservation() {
        Image image = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(image);
        CameraImageReader.Frame frame = source.acquire();
        source.close();
        ZslShotQueue queue = new ZslShotQueue(() -> {}, e -> fail(e.toString()));
        assertTrue(queue.tryBeginCapture());
        queue.submit(task -> { throw new RejectedExecutionException(); }, null, List.of(frame),
                raw -> fail("rejected worker ran"));
        assertFalse(queue.hasWork());
        verify(image).close();
        verify(reader).close();
    }
}
