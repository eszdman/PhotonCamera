package com.particlesdevs.photoncamera.processing.microPipeline;

import java.util.Arrays;

/** One live stream. Only the RAW worker aggregates, formats and emits reports. */
public final class PreviewStats {
    private static final long WINDOW_NS = 10_000_000_000L;
    private final Timing develop = new Timing(), lut = new Timing();
    private long start;
    private boolean started;
    private int taken, dropped;
    // GL writes only on fresh sharp draws, never early PBO passes or UI redraws.
    private int draws, matched, reused, missing;
    private long lastLut, ageSum, ageMax;

    void begin(long now, int superseded) {
        if (!started) {
            start = now;
            started = true;
        }
        taken++;
        dropped += superseded;
    }

    void developed(long elapsed) { develop.add(elapsed); }
    public void fitted(long elapsed) { lut.add(elapsed); }

    public synchronized void drawn(long frame, long applied) {
        if (frame <= 0) return;
        draws++;
        if (applied <= 0 || applied > frame) {
            missing++;
            lastLut = 0;
            return;
        }
        if (applied == frame) matched++;
        else if (applied == lastLut) reused++;
        lastLut = applied;
        ageSum += frame - applied;
        ageMax = Math.max(ageMax, frame - applied);
    }

    boolean due(long now) { return taken != 0 && now - start >= WINDOW_NS; }

    String summary(long now, int workers) {
        int frames, exact, repeats, none;
        long sum, max;
        synchronized (this) {
            frames = draws; exact = matched; repeats = reused; none = missing;
            sum = ageSum; max = ageMax;
            draws = matched = reused = missing = 0;
            ageSum = ageMax = 0;
            // Retain the previous texture stamp across reporting boundaries.
        }
        long elapsed = now - start;
        String line = "WYSIWYG " + tenth(elapsed, 1_000_000_000L) + "s"
                + " rawFps=" + tenth((taken + dropped) * 1_000_000_000L, elapsed)
                + " developedFps=" + tenth(develop.count * 1_000_000_000L, elapsed)
                + " drawFps=" + tenth(frames * 1_000_000_000L, elapsed)
                + " dropped=" + percent(dropped, taken + dropped)
                + " ms(avg/p95/max) develop=" + develop.stats() + " lut=" + lut.stats()
                + " workers=" + workers + " draws=" + frames
                + " matched=" + percent(exact, frames) + " late=" + percent(frames - exact - repeats - none, frames)
                + " reused=" + percent(repeats, frames) + " noLut=" + percent(none, frames)
                + " ageMs(avg/max)=" + (frames == none ? "-" : tenth(sum, (frames - none) * 1_000_000L)
                + "/" + tenth(max, 1_000_000L));
        develop.reset(); lut.reset();
        start = now;
        taken = dropped = 0;
        return line;
    }

    private static String percent(int part, int total) {
        return total == 0 ? "-" : tenth(part * 100L, total) + "%";
    }

    private static String tenth(long value, long divisor) {
        long n = Math.round(10.0 * value / divisor);
        return n / 10 + "." + n % 10;
    }

    private static final class Timing {
        // 0.1 ms bins, plus overflow. Keep the true maximum even on very slow devices.
        final int[] bins = new int[1002];
        int count;
        long sum, max;

        void add(long ns) {
            count++;
            sum += ns;
            max = Math.max(max, ns);
            bins[(int) Math.min(bins.length - 1, (ns + 50_000L) / 100_000L)]++;
        }

        String stats() {
            if (count == 0) return "-";
            int target = (count * 95 + 99) / 100, i = 0;
            while ((target -= bins[i]) > 0) i++;
            return tenth(sum, count * 1_000_000L) + "/" + (i == bins.length - 1 ? ">100" : tenth(i, 10))
                    + "/" + tenth(max, 1_000_000L);
        }

        void reset() {
            Arrays.fill(bins, 0);
            count = 0;
            sum = max = 0;
        }
    }
}
