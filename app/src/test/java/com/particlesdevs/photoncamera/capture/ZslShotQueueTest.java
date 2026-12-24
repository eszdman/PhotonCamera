package com.particlesdevs.photoncamera.capture;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class ZslShotQueueTest {
    private final List<Integer> saved = new ArrayList<>();
    private final List<RuntimeException> errors = new ArrayList<>();
    private final List<Boolean> pending = new ArrayList<>();
    private final ZslShotQueue queue = new ZslShotQueue(this::stateChanged, errors::add);

    private synchronized void stateChanged() {
        pending.add(queue.hasWork());
    }

    @Test public void nextShotsCanCopyWhileFirstEncodesAndDrainInOrder() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch encoding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertTrue(queue.tryBeginCapture());
            assertFalse(queue.tryBeginCapture()); // only one ring drain/copy at once
            Future<?> drain = worker.submit(() -> queue.enqueue(100, () -> {
                encoding.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                saved.add(1);
            }));
            assertTrue(encoding.await(5, TimeUnit.SECONDS));
            assertTrue(queue.hasWork());
            assertTrue(queue.tryBeginCapture());
            queue.enqueue(200, () -> {
                assertFalse(queue.isBlocked()); // slot returned before second encode
                saved.add(2);
            });
            assertTrue(queue.tryBeginCapture());
            queue.enqueue(300, () -> saved.add(3));
            assertFalse(queue.tryBeginCapture());
            assertTrue(saved.isEmpty());
            release.countDown();
            drain.get(5, TimeUnit.SECONDS);
            assertEquals(Arrays.asList(1, 2, 3), saved);
            assertEquals(Arrays.asList(true, true, true, true, true, false), pending);
            assertTrue(errors.isEmpty());
            assertFalse(queue.hasWork());
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test public void abortAndSaveErrorDoNotLoseTheNextShot() {
        assertTrue(queue.tryBeginCapture());
        queue.enqueue(1, () -> {
            assertTrue(queue.tryBeginCapture());
            queue.cancelCapture(); // e.g. on-demand timeout or empty ring
            assertTrue(queue.hasWork());
            assertTrue(queue.tryBeginCapture());
            queue.enqueue(1, () -> saved.add(2));
            throw new IllegalStateException("encoder failure");
        });
        assertEquals(1, errors.size());
        assertEquals(Arrays.asList(2), saved);
        assertFalse(queue.hasWork());
        assertTrue(queue.tryBeginCapture());
        queue.cancelCapture();
        assertFalse(queue.isBlocked());
    }

    @Test public void finishingSaveDoesNotUnlockAnOngoingCopy() {
        assertTrue(queue.tryBeginCapture());
        queue.enqueue(1, () -> assertTrue(queue.tryBeginCapture()));
        assertTrue(queue.hasWork());
        assertTrue(queue.isBlocked());
        queue.enqueue(1, () -> saved.add(2));
        assertFalse(queue.hasWork());
    }

    @Test public void nativeMemoryPressureBlocksAdmissionUntilBuffersAreReleased() {
        assertTrue(queue.tryBeginCapture());
        queue.enqueue(300L << 20, () -> {
            assertTrue(queue.tryBeginCapture());
            queue.enqueue(250L << 20, () -> assertFalse(queue.isBlocked()));
            assertFalse(queue.tryBeginCapture());
        });
        assertFalse(queue.isBlocked());
        assertTrue(queue.tryBeginCapture());
        queue.enqueue(600L << 20, () -> assertTrue(queue.isBlocked()));
        assertFalse(queue.isBlocked());
    }
}
