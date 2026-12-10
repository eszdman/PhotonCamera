package com.particlesdevs.photoncamera.gallery.helper;

import com.particlesdevs.photoncamera.gallery.files.RawInputType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Android-free admission, immutable input snapshots and sequential batch accounting. */
final class RawReprocessQueue {
    static final class Input {
        final String uri;
        final String name;
        final String path;

        Input(String uri, String name, String path) {
            this.uri = uri;
            this.name = name;
            this.path = path;
        }
    }

    static final class Progress {
        final boolean running;
        final int total, completed, succeeded, failed;
        final String currentName, savedName;
        final Throwable failure;

        Progress(boolean running, int total, int completed, int succeeded, int failed,
                 String currentName, String savedName, Throwable failure) {
            this.running = running;
            this.total = total;
            this.completed = completed;
            this.succeeded = succeeded;
            this.failed = failed;
            this.currentName = currentName;
            this.savedName = savedName;
            this.failure = failure;
        }
    }

    interface Processor { String process(Input input) throws Exception; }
    interface Observer { void update(Progress progress); }

    private List<Input> pending = Collections.emptyList();
    private boolean running;
    private volatile boolean stopped;

    /** Returns zero when rejected; only accepted RAW inputs count toward the total. */
    synchronized int accept(List<Input> inputs) {
        if (running || stopped || inputs == null) return 0;
        List<Input> snapshot = new ArrayList<>();
        Set<String> uris = new HashSet<>();
        Set<String> paths = new HashSet<>();
        for (Input input : inputs) {
            if (input == null || RawInputType.of(input.name) == RawInputType.OTHER) continue;
            boolean hasUri = input.uri != null && !input.uri.isEmpty();
            boolean hasPath = input.path != null && !input.path.isEmpty();
            // Invalid/unavailable inputs remain failures rather than silently disappearing.
            if ((hasUri && uris.contains(input.uri)) || (hasPath && paths.contains(input.path))) continue;
            if (hasUri) uris.add(input.uri);
            if (hasPath) paths.add(input.path);
            snapshot.add(input);
        }
        if (snapshot.isEmpty()) return 0;
        pending = Collections.unmodifiableList(snapshot);
        running = true;
        return pending.size();
    }

    synchronized boolean isRunning() { return running; }
    void stop() { stopped = true; }

    /** Run once for each accepted batch, on the shared serial rendering worker. */
    void run(Processor processor, Observer observer) {
        final List<Input> inputs;
        synchronized (this) { inputs = pending; }
        int completed = 0, succeeded = 0, failed = 0;
        String savedName = null;
        Throwable failure = null;
        try {
            for (Input input : inputs) {
                if (stopped) return;
                observer.update(new Progress(true, inputs.size(), completed, succeeded, failed,
                        input.name, savedName, failure));
                try {
                    String saved = processor.process(input);
                    if (stopped) return;
                    if (saved == null) throw new IllegalStateException("Image was not published");
                    savedName = saved;
                    succeeded++;
                } catch (Exception | OutOfMemoryError | LinkageError problem) {
                    if (stopped) return;
                    failure = problem;
                    failed++;
                }
                completed++;
                observer.update(new Progress(true, inputs.size(), completed, succeeded, failed,
                        null, savedName, failure));
            }
        } finally {
            synchronized (this) {
                pending = Collections.emptyList();
                running = false;
            }
        }
        // Terminal observers may immediately admit a new batch. Release the old batch first.
        if (!stopped) observer.update(new Progress(false, inputs.size(), completed, succeeded,
                failed, null, savedName, failure));
    }
}
