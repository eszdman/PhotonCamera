package com.particlesdevs.photoncamera.processing.microPipeline;

import android.content.SharedPreferences;

import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class MicroPipelineStreamTest {
    private final SharedPreferences prefs = mock(SharedPreferences.class);
    private final CountDownLatch countsOnly = new CountDownLatch(1);
    private final CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
    private final CountDownLatch destroyed = new CountDownLatch(1), reloaded = new CountDownLatch(1);
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final List<Integer> results = new ArrayList<>();
    private final List<Long> intervals = new ArrayList<>();
    private final List<Thread> threads = new ArrayList<>();
    private final ByteBuffer spare = ByteBuffer.allocateDirect(MicroPipeline.RGBA_BYTES);
    private final float[] matrix = new float[9], gains = new float[3];
    private int configures, affinities;
    private boolean denyAffinity;

    private final MicroPipeline.Backend backend = new MicroPipeline.Backend() {
        @Override public int preferEfficiencyCores() {
            threads.add(Thread.currentThread());
            affinities++;
            if (denyAffinity) throw new SecurityException("unavailable");
            return 2;
        }
        @Override public long create() {
            threads.add(Thread.currentThread());
            return 7;
        }
        @Override public boolean configure(long handle, String[] preferences) {
            threads.add(Thread.currentThread());
            if (++configures == 2) reloaded.countDown();
            return true;
        }
        @Override public boolean develop(long handle, ByteBuffer linear, float[] m, float[] g,
                                         float sat, float contrast, float shadows, float variance,
                                         long intervalNs, ByteBuffer out) {
            threads.add(Thread.currentThread());
            if (intervals.isEmpty()) {
                entered.countDown();
                try {
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("blocked");
                } catch (InterruptedException e) { throw new IllegalStateException(e); }
            } else if (out != spare) throw new IllegalStateException("did not recycle output");
            int id = linear.getInt(0);
            if (id != m[0] || id != g[0] || id != sat || id != variance)
                throw new IllegalStateException("metadata was overwritten");
            intervals.add(intervalNs);
            out.putInt(0, id);
            return true;
        }
        @Override public boolean applyPostLut(long handle, ByteBuffer table) {
            threads.add(Thread.currentThread());
            return handle == 7 && table.limit() == 4 * 4913;
        }
        @Override public void destroy(long handle) {
            threads.add(Thread.currentThread());
            destroyed.countDown();
        }
    };

    private MicroPipelineStream open(CountDownLatch delivered) {
        return new MicroPipelineStream(prefs, (time, counts, rgba, rotation, mirror) -> {
            threads.add(Thread.currentThread());
            if (time != counts[0] * 1_000_000L || rotation != 90 || !mirror ||
                    (rgba != null && rgba.getInt(0) != counts[0]))
                throw new IllegalStateException("torn frame");
            results.add(rgba == null ? -counts[0] : counts[0]);
            if (rgba == null) countsOnly.countDown();
            delivered.countDown();
            return rgba == null ? null : spare;
        }, 90, true, failure::set, backend);
    }

    private MicroPipelineStream.Slot offer(MicroPipelineStream stream, int id, boolean color) {
        return offer(stream, id, color, id * 1_000_000L);
    }

    private MicroPipelineStream.Slot offer(MicroPipelineStream stream, int id, boolean color, long timestamp) {
        MicroPipelineStream.Slot slot = stream.acquire();
        assertNotNull(slot);
        slot.linear.putInt(0, id);
        slot.counts[0] = id;
        matrix[0] = gains[0] = id;
        if (color) slot.setColor(matrix, gains, id, 0, 0, id);
        stream.submit(slot, timestamp);
        matrix[0] = gains[0] = -1;
        return slot;
    }

    private void checkStopped() throws InterruptedException {
        assertTrue(destroyed.await(5, TimeUnit.SECONDS));
        assertNull(failure.get());
        assertEquals(1, affinities);
        Thread owner = threads.get(0);
        assertNotSame(Thread.currentThread(), owner);
        for (Thread t : threads) assertSame(owner, t);
        owner.join(5000);
        assertFalse(owner.isAlive());
        verify(prefs).unregisterOnSharedPreferenceChangeListener(any());
    }

    @Test public void correctionCoalescesAndRunsOnTheExistingWorker() throws Exception {
        CountDownLatch fitted = new CountDownLatch(1);
        try (MicroPipelineStream stream = open(new CountDownLatch(1))) {
            offer(stream, 1, true);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            stream.scheduleCorrection(look -> failure.set(new IllegalStateException("obsolete fit")));
            MicroPipelineStream.Correction task = look -> {
                if (!look.apply(ByteBuffer.allocateDirect(4 * 4913))) throw new IllegalStateException("missing worker LUT");
                threads.add(Thread.currentThread());
                fitted.countDown();
            };
            for (int i = 0; i < 100; ++i) stream.scheduleCorrection(task);
            resume.countDown();
            assertTrue(fitted.await(5, TimeUnit.SECONDS));
        } finally {
            resume.countDown();
        }
        checkStopped();
    }

    @Test public void busyWorkerKeepsOnlyLatestAndReportsCameraCadence() throws Exception {
        CountDownLatch delivered = new CountDownLatch(2);
        PreviewStats stats;
        try (MicroPipelineStream stream = open(delivered)) {
            stats = stream.stats;
            MicroPipelineStream.Slot active = offer(stream, 1, true);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            MicroPipelineStream.Slot pending = offer(stream, 2, true);
            assertNotSame(active, pending);
            for (int i = 3; i <= 121; ++i) assertSame(pending, offer(stream, i, true));
            assertEquals(1, active.linear.getInt(0));
            resume.countDown();
            assertTrue(delivered.await(5, TimeUnit.SECONDS));
        } finally { resume.countDown(); }
        checkStopped();
        assertTrue(stats.summary(System.nanoTime(), 1).contains("dropped=98.3%")); // 119 of 121
        assertEquals(Arrays.asList(1,121), results);
        assertEquals(Arrays.asList(0L, 1_000_000L), intervals); // Not the 120 ms render gap.
    }

    @Test public void cadenceResetsAndRecoversOnTheNextSubmission() throws Exception {
        Semaphore displayed = new Semaphore(0);
        resume.countDown();
        try (MicroPipelineStream stream = new MicroPipelineStream(prefs, (time, counts, pixels, rotation, mirror) -> {
            displayed.release();
            return pixels == null ? null : spare;
        }, 90, true, failure::set, backend)) {
            long timestamp = 2_000_000_000L;
            long[] deltas = {0, 500_000_000, 500_000_001, 15, 0, 16, -100, 17, 18, 19};
            for (int i = 0; i < deltas.length; ++i) {
                timestamp += deltas[i];
                offer(stream, i + 1, i != 8, timestamp); // Counts-only still advances camera cadence.
                assertTrue(displayed.tryAcquire(5, TimeUnit.SECONDS));
            }
        }
        checkStopped();
        assertEquals(Arrays.asList(0L, 500_000_000L, 0L, 15L, 0L, 16L, 0L, 17L, 19L), intervals);
    }

    @Test public void delayedSinkDoesNotLockOutProducer() throws Exception {
        CountDownLatch publishing = new CountDownLatch(1), release = new CountDownLatch(1);
        CountDownLatch latest = new CountDownLatch(1);
        resume.countDown();
        try (MicroPipelineStream stream = new MicroPipelineStream(prefs, (time, counts, pixels, rotation, mirror) -> {
            if (counts[0] == 1) {
                publishing.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("producer blocked");
                } catch (InterruptedException e) { throw new IllegalStateException(e); }
            }
            results.add(counts[0]);
            if (time == 3_000_000L) latest.countDown();
            return spare;
        }, 90, true, failure::set, backend)) {
            offer(stream, 1, true);
            assertTrue(publishing.await(5, TimeUnit.SECONDS));
            try {
                assertSame(offer(stream, 2, true), offer(stream, 3, true));
            } finally { release.countDown(); }
            assertTrue(latest.await(5, TimeUnit.SECONDS));
        }
        checkStopped();
        assertEquals(Arrays.asList(1,3), results);
    }

    @Test public void shutdownDiscardsBothActiveAndPendingBeforeFreeing() throws Exception {
        MicroPipelineStream stream = open(new CountDownLatch(1));
        try {
            offer(stream, 1, true);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            offer(stream, 2, true);
            stream.close();
            assertNull(stream.acquire());
            assertEquals(1, destroyed.getCount());
        } finally { stream.close(); resume.countDown(); }
        checkStopped();
        assertTrue(results.isEmpty());
        assertEquals(1, intervals.size());
    }

    @Test public void deniedAffinityStillRendersAndReloadsOnWorker() throws Exception {
        denyAffinity = true;
        CountDownLatch displayed = new CountDownLatch(1);
        try (MicroPipelineStream stream = open(displayed)) {
            offer(stream, 1, true);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            ArgumentCaptor<SharedPreferences.OnSharedPreferenceChangeListener> listener =
                    ArgumentCaptor.forClass(SharedPreferences.OnSharedPreferenceChangeListener.class);
            verify(prefs).registerOnSharedPreferenceChangeListener(listener.capture());
            for (int i=0;i<10;++i) listener.getValue().onSharedPreferenceChanged(prefs, null);
            resume.countDown();
            assertTrue(displayed.await(5, TimeUnit.SECONDS));
            assertTrue(reloaded.await(5, TimeUnit.SECONDS));
        } finally { resume.countDown(); }
        checkStopped();
        assertEquals(2, configures);
        assertEquals(Arrays.asList(1), results);
    }

    @Test public void missingMetadataDoesNotReusePreviousColor() throws Exception {
        CountDownLatch first = new CountDownLatch(1);
        try (MicroPipelineStream stream = open(first)) {
            resume.countDown();
            offer(stream, 1, true);
            assertTrue(first.await(5, TimeUnit.SECONDS));
            offer(stream, 2, false);
            assertTrue(countsOnly.await(5, TimeUnit.SECONDS));
        }
        checkStopped();
        assertEquals(Arrays.asList(1,-2), results);
        assertEquals(1, intervals.size());
    }
}
