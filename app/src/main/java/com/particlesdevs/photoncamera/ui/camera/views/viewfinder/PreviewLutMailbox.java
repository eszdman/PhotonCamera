package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import com.particlesdevs.photoncamera.processing.microPipeline.MicroPipelineStream;
import com.particlesdevs.photoncamera.processing.microPipeline.PreviewStats;

import java.nio.ByteBuffer;
import java.util.function.Consumer;

/** One stream. The GL thread never runs or joins a fit. The existing RAW worker
 * receives at most one pending task, even if both inputs arrive while fitting. */
final class PreviewLutMailbox implements MicroPipelineStream.Correction {
    private final Consumer<MicroPipelineStream.Correction> enqueue;
    private final PreviewLutPairs pairs = new PreviewLutPairs();
    private final PreviewCube cube = new PreviewCube();
    private final int[] dsp = new int[PreviewCube.STATS], raw = new int[PreviewCube.STATS];
    private ByteBuffer working = ByteBuffer.allocateDirect(PreviewCube.BYTES);
    private ByteBuffer published = ByteBuffer.allocateDirect(PreviewCube.BYTES);
    private volatile long latest;
    private volatile long systemTime;

    final PreviewStats stats;

    PreviewLutMailbox(Consumer<MicroPipelineStream.Correction> enqueue, PreviewStats stats) {
        this.enqueue = enqueue;
        this.stats = stats;
    }

    void developed(long timestamp, int[] counts) {
        pairs.developed(timestamp, counts);
        if (systemTime >= timestamp) enqueue.accept(this);
    }

    void system(long timestamp, int[] counts) {
        systemTime = timestamp;
        pairs.dsp(timestamp, counts);
        enqueue.accept(this);
    }

    @Override public void run(MicroPipelineStream.PostLut look) {
        long now = systemTime;
        long stamp = pairs.take(now, dsp, raw);
        if (stamp == 0 || now - stamp > PreviewLut.MAX_AGE_NS) return;
        long start = System.nanoTime();
        if (!cube.fit(stamp, dsp, raw, working)) return;
        // The creative LUT sees the finished global cube, never the estimator's history.
        if (look != null) look.apply(working);
        stats.fitted(System.nanoTime() - start);
        synchronized (this) {
            ByteBuffer spare = published;
            published = working;
            working = spare;
            working.clear();
            latest = stamp;
        }
    }

    long latest() { return latest; }

    // The cube copy is the only operation shared with publication. Never hold
    // this lock during curve fitting, GL calls or while waiting for a frame.
    synchronized long copyNewer(long previous, long now, ByteBuffer out) {
        if (latest <= previous || latest > now || now - latest > PreviewLut.MAX_AGE_NS) return 0;
        published.rewind();
        out.clear();
        out.put(published);
        out.flip();
        published.rewind();
        return latest;
    }
}
