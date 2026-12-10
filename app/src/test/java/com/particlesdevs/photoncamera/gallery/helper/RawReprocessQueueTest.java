package com.particlesdevs.photoncamera.gallery.helper;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class RawReprocessQueueTest {
    private static RawReprocessQueue.Input input(String name) {
        return new RawReprocessQueue.Input("content://images/" + name, name, "/photos/" + name);
    }

    @Test public void filtersAndDeduplicatesUriOrPathInSelectionOrder() {
        RawReprocessQueue queue = new RawReprocessQueue();
        assertEquals(2, queue.accept(Arrays.asList(null, input("a.DNG"), input("x.jpg"),
                input("a.DNG"), new RawReprocessQueue.Input("content://other", "alias.dng", "/photos/a.DNG"),
                new RawReprocessQueue.Input("content://images/a.DNG", "alias2.dng", "/elsewhere"), input("b.dng"))));
        List<String> visited = new ArrayList<>();
        queue.run(item -> { visited.add(item.name); return item.name + ".jpg"; }, ignored -> {});
        assertEquals(Arrays.asList("a.DNG", "b.dng"), visited);
    }

    @Test public void admitsBurstsAndDngsTogetherButNotPendingArchives() {
        RawReprocessQueue queue = new RawReprocessQueue();
        assertEquals(3, queue.accept(Arrays.asList(input("still.DnG"), input("burst.ZIP"),
                input("burst.CrAw"), input("burst.zip.pending"), input("burst.CrAw"))));
        List<String> visited = new ArrayList<>();
        queue.run(item -> { visited.add(item.name); return "output.jpg"; }, ignored -> {});
        assertEquals(Arrays.asList("still.DnG", "burst.ZIP", "burst.CrAw"), visited);
    }

    @Test public void rejectsEmptyAndBusyAndCopiesInputList() {
        RawReprocessQueue queue = new RawReprocessQueue();
        assertEquals(0, queue.accept(null));
        assertEquals(0, queue.accept(Collections.emptyList()));
        assertEquals(0, queue.accept(Collections.singletonList(input("x.jpeg"))));
        List<RawReprocessQueue.Input> selected = new ArrayList<>(Collections.singletonList(input("a.dng")));
        assertEquals(1, queue.accept(selected));
        selected.clear();
        selected.add(input("replacement.dng"));
        assertTrue(queue.isRunning());
        assertEquals(0, queue.accept(selected));
        List<String> visited = new ArrayList<>();
        queue.run(item -> { visited.add(item.name); return "a.jpg"; }, ignored -> {});
        assertEquals(Collections.singletonList("a.dng"), visited);
        assertFalse(queue.isRunning());
        assertEquals(1, queue.accept(selected));
    }

    @Test public void continuesFailuresAndEmitsOnlyOneFinalSummary() {
        RawReprocessQueue queue = new RawReprocessQueue();
        queue.accept(Arrays.asList(input("a.dng"), input("bad.dng"), input("c.dng")));
        IOException failure = new IOException("render failed");
        List<String> calls = new ArrayList<>();
        List<RawReprocessQueue.Progress> progress = new ArrayList<>();
        queue.run(item -> {
            calls.add(item.name);
            if (item.name.equals("bad.dng")) throw failure;
            return item.name + ".jpg";
        }, progress::add);
        assertEquals(Arrays.asList("a.dng", "bad.dng", "c.dng"), calls);
        RawReprocessQueue.Progress last = progress.get(progress.size() - 1);
        assertFalse(last.running);
        assertEquals(3, last.total);
        assertEquals(3, last.completed);
        assertEquals(2, last.succeeded);
        assertEquals(1, last.failed);
        assertEquals("c.dng.jpg", last.savedName);
        assertSame(failure, last.failure);
        assertNull(last.currentName);
        for (int i = 0; i < progress.size() - 1; i++) assertTrue(progress.get(i).running);
        assertEquals("a.dng", progress.get(0).currentName);
        assertEquals(0, progress.get(0).completed);
    }

    @Test public void nativeErrorsAndUnavailableInputsDoNotAbortRemainingItems() {
        RawReprocessQueue queue = new RawReprocessQueue();
        queue.accept(Arrays.asList(input("oom.dng"), input("link.dng"), input("missing.dng"), input("ok.dng")));
        List<RawReprocessQueue.Progress> progress = new ArrayList<>();
        queue.run(item -> {
            if (item.name.equals("oom.dng")) throw new OutOfMemoryError("native memory");
            if (item.name.equals("link.dng")) throw new UnsatisfiedLinkError("native library");
            if (item.name.equals("missing.dng")) return null;
            return "ok.heic";
        }, progress::add);
        RawReprocessQueue.Progress last = progress.get(progress.size() - 1);
        assertEquals(4, last.completed);
        assertEquals(3, last.failed);
        assertEquals(1, last.succeeded);
        assertEquals("ok.heic", last.savedName);
    }

    @Test public void allFailuresFinishAndNextBatchResetsAccounting() {
        RawReprocessQueue queue = new RawReprocessQueue();
        queue.accept(Arrays.asList(input("a.dng"), input("b.dng")));
        List<RawReprocessQueue.Progress> progress = new ArrayList<>();
        queue.run(item -> { throw new IOException("unavailable"); }, progress::add);
        RawReprocessQueue.Progress failed = progress.get(progress.size() - 1);
        assertFalse(failed.running);
        assertEquals(2, failed.completed);
        assertEquals(2, failed.failed);
        assertEquals(0, failed.succeeded);
        assertNull(failed.savedName);
        assertNotNull(failed.failure);
        assertEquals(1, queue.accept(Collections.singletonList(input("next.dng"))));
        queue.run(item -> "next.jpg", progress::add);
        RawReprocessQueue.Progress next = progress.get(progress.size() - 1);
        assertEquals(1, next.total);
        assertEquals(1, next.completed);
        assertEquals(1, next.succeeded);
        assertEquals(0, next.failed);
        assertNull(next.failure);
    }

    @Test public void terminalObserverSeesIdleAndCanAdmitNextBatch() {
        RawReprocessQueue queue = new RawReprocessQueue();
        queue.accept(Collections.singletonList(input("first.dng")));
        AtomicBoolean terminal = new AtomicBoolean();
        queue.run(item -> "first.jpg", progress -> {
            if (!progress.running) {
                terminal.set(true);
                assertFalse(queue.isRunning());
                assertEquals(1, queue.accept(Collections.singletonList(input("next.dng"))));
            }
        });
        assertTrue(terminal.get());
        assertTrue(queue.isRunning());
        List<String> visited = new ArrayList<>();
        queue.run(item -> { visited.add(item.name); return "next.jpg"; }, ignored -> {});
        assertEquals(Collections.singletonList("next.dng"), visited);
        assertFalse(queue.isRunning());
    }

    @Test public void stopDuringItemClosesItAndNeverStartsTheNextOrEmitsFinal() {
        RawReprocessQueue queue = new RawReprocessQueue();
        queue.accept(Arrays.asList(input("a.dng"), input("b.dng")));
        List<String> calls = new ArrayList<>();
        List<RawReprocessQueue.Progress> progress = new ArrayList<>();
        AtomicBoolean closed = new AtomicBoolean();
        queue.run(item -> {
            try {
                calls.add(item.name);
                queue.stop();
                return "a.jpg";
            } finally { closed.set(true); }
        }, progress::add);
        assertTrue(closed.get());
        assertEquals(Collections.singletonList("a.dng"), calls);
        assertFalse(queue.isRunning());
        assertEquals(0, queue.accept(Collections.singletonList(input("c.dng"))));
        for (RawReprocessQueue.Progress state : progress) assertTrue(state.running);
    }

    @Test public void stopBeforeWorkerStartsDoesNoWork() {
        RawReprocessQueue queue = new RawReprocessQueue();
        queue.accept(Collections.singletonList(input("a.dng")));
        queue.stop();
        queue.run(item -> { fail("must not render"); return null; }, ignored -> fail("no final event"));
        assertFalse(queue.isRunning());
    }

    @Test public void nextItemAndFinalCompletionWaitForPublication() throws Exception {
        RawReprocessQueue queue = new RawReprocessQueue();
        queue.accept(Arrays.asList(input("a.dng"), input("b.dng")));
        CountDownLatch publishing = new CountDownLatch(1);
        CountDownLatch scanned = new CountDownLatch(1);
        AtomicBoolean secondStarted = new AtomicBoolean();
        AtomicBoolean finished = new AtomicBoolean();
        Thread worker = new Thread(() -> queue.run(item -> {
            if (item.name.equals("a.dng")) {
                publishing.countDown();
                if (!scanned.await(5, TimeUnit.SECONDS)) throw new IOException("scan timeout");
            } else secondStarted.set(true);
            return item.name + ".jpg";
        }, state -> { if (!state.running) finished.set(true); }));
        worker.start();
        try {
            assertTrue(publishing.await(5, TimeUnit.SECONDS));
            assertFalse(secondStarted.get());
            assertFalse(finished.get());
            assertEquals(0, queue.accept(Collections.singletonList(input("busy.dng"))));
        } finally {
            scanned.countDown();
            worker.join(5000);
        }
        assertFalse(worker.isAlive());
        assertTrue(secondStarted.get());
        assertTrue(finished.get());
    }
}
