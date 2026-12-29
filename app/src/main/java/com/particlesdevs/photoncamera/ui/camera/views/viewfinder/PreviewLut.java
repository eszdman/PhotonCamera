package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import java.nio.ByteBuffer;

/** Single-owner DSP to developed RGB transfer. All timestamps use the sensor clock. */
final class PreviewLut {
    private static final int BINS = 256;
    private static final int PIXELS = 320 * 240;
    static final long MAX_AGE_NS = 350_000_000L;
    // Two six-bin box filters form the triangle below. Even box width
    // cancels alternating-bin ripple before the monotone slope fit.
    private static final int RADIUS = 5;

    private final float[] offset = new float[BINS];
    private final float[] target = new float[3 * BINS];
    private long lastMatchNs, latestSensorNs;

    void reset() {
        lastMatchNs = latestSensorNs = 0;
    }

    /** Remember the live preview time so a late readback cannot revive an expired LUT. */
    boolean valid(long nowSensorNs) {
        latestSensorNs = Math.max(latestSensorNs, nowSensorNs);
        return lastMatchNs > 0 && nowSensorNs >= lastMatchNs
                && latestSensorNs - lastMatchNs <= MAX_AGE_NS;
    }

    /** Borrow channel-major counts. On success write RGBA8 without advancing the buffer. */
    boolean update(long timestampNs, int[] dsp, int[] developed, ByteBuffer rgba) {
        if (timestampNs <= lastMatchNs || latestSensorNs - timestampNs > MAX_AGE_NS
                || rgba == null || !rgba.isDirect() || rgba.isReadOnly() || rgba.limit() < 4 * BINS) return false;
        int sourceMask = fitMask(dsp), targetMask = fitMask(developed);
        if (sourceMask < 0 || targetMask < 0) return false;
        int full = sourceMask & targetMask;
        // A weak histogram alone cannot justify a transfer. Paired RGB
        // observations still constrain the cube in low-contrast scenes.
        if (full != 7 && (dsp.length != PreviewCube.STATS || developed.length != PreviewCube.STATS))
            return false;

        for (int base = 0; base < target.length; base += BINS) {
            if ((full & (1 << (base / BINS))) != 0) {
                match(dsp, developed, base);
                smooth(base, dsp);
            } else {
                anchor(base, median(dsp, base), median(developed, base));
            }
        }

        // Keep within-frame bin smoothing only. The previous frame may have
        // had a different system exposure, even at the shortest cadence.
        for (int x = 0; x < BINS; x++) {
            for (int c = 0; c < 3; c++) {
                rgba.put(4 * x + c, (byte) Math.round(x + target[c * BINS + x]));
            }
            rgba.put(4 * x + 3, (byte) 255);
        }
        lastMatchNs = timestampNs;
        return true;
    }

    // Malformed counts invalidate the pair; lack of contrast only disables
    // full quantile fitting for the channel that has insufficient evidence.
    private static int fitMask(int[] counts) {
        if (counts == null || (counts.length != 3 * BINS && counts.length != PreviewCube.STATS)) return -1;
        int mask = 0;
        for (int base = 0; base < 3 * BINS; base += BINS) {
            int total = 0, populated = 0, low = -1, high = -1;
            for (int x = 0; x < BINS; x++) {
                int n = counts[base + x];
                if (n < 0 || n > PIXELS - total) return -1;
                total += n;
                if (n >= PIXELS / 1000) populated++;
                if (low < 0 && total >= PIXELS / 20) low = x;
                if (high < 0 && total >= PIXELS * 19 / 20) high = x;
            }
            if (total != PIXELS) return -1;
            if (populated >= 8 && high - low >= 12 && counts[base] + counts[base + 255] <= PIXELS / 2)
                mask |= 1 << (base / BINS);
        }
        return mask;
    }

    private static int median(int[] counts, int base) {
        int rank = PIXELS / 2;
        for (int x = 0; x < 255; ++x) if ((rank -= counts[base + x]) <= 0) return x;
        return 255;
    }

    // A narrow shadow histogram can have only a few distinct DSP codes.
    // Fit one monotone exposure anchor rather than stretching individual bins.
    private void anchor(int base, int source, int developed) {
        int pivot = Math.max(1, Math.min(254, source));
        float delta = clamp(Math.max(1, Math.min(254, developed)) - pivot, 48);
        float left = delta / pivot, right = delta / (255 - pivot);
        for (int x = 0; x < BINS; ++x) target[base + x] = x <= pivot ? left * x : right * (255 - x);
    }

    private void match(int[] dsp, int[] developed, int base) {
        int y = 0, remaining = developed[base], rank = 0, previous = 0;
        offset[0] = 0;
        for (int x = 0; x < BINS; x++) {
            // Average the full interval of target ranks belonging to each source bin.
            // Both cursors only move forward; ties do not snap to either CDF edge.
            int count = dsp[base + x], sum = 0;
            for (int left = count; left > 0; ) {
                while (remaining == 0) remaining = developed[base + ++y];
                int take = Math.min(left, remaining);
                sum += take * y;
                left -= take;
                remaining -= take;
            }
            rank += count;
            if (x == 0) continue;
            if (x == 255) {
                offset[x] = 0;
            } else {
                // Don't let isolated pixels or the outer half-percent anchor a long gap.
                if (count < 16 || rank <= PIXELS / 200 || rank - count >= PIXELS - PIXELS / 200) continue;
                offset[x] = clamp((float) sum / count - x, 48);
            }
            float slope = (offset[x] - offset[previous]) / (x - previous);
            for (int i = previous + 1; i < x; i++) {
                offset[i] = offset[previous] + slope * (i - previous);
            }
            previous = x;
        }
    }

    // Reusable pool-adjacent-violators scratch. A block is a run of bins
    // sharing the same slope-limited offset relative to the allowed ramp.
    private final float[] levels = new float[BINS];
    private final int[] start = new int[BINS], weight = new int[BINS];

    private void smooth(int base, int[] dsp) {
        int blocks = 0;
        float ramp = 0;
        for (int x = 0; x < BINS; x++) {
            float sum = 0;
            for (int i = Math.max(0, x - RADIUS); i <= Math.min(255, x + RADIUS); i++) {
                sum += offset[i] * (RADIUS + 1 - Math.abs(i - x));
            }
            float delta = sum / ((RADIUS + 1) * (RADIUS + 1));
            // Allow a slope of 2 in sparse regions and up to 3 when many
            // pixels must be spread over a wider band in the developed image.
            int count = dsp[base + x];
            ramp += Math.max(1f, Math.min(2f, count * (256f / PIXELS)));
            target[base + x] = ramp;
            start[blocks] = x;
            weight[blocks] = Math.max(1, count);
            levels[blocks++] = delta - ramp;
            // Slope limiting becomes a non-increasing fit after removing the
            // ramp. Weight by DSP population so a sparse shadow cannot drag
            // the entire midtone curve down in just one channel.
            while (blocks > 1 && levels[blocks - 2] < levels[blocks - 1]) {
                int j = --blocks;
                weight[j - 1] += weight[j];
                levels[j - 1] += (levels[j] - levels[j - 1]) * weight[j] / weight[j - 1];
            }
        }
        for (int x = 255; x >= 0; x--) {
            float delta = levels[blocks - 1] + target[base + x];
            // Fixed black and white, with no clipping of interior codes.
            float rise = Math.min(x, headroom(255 - x));
            float fall = Math.min(255 - x, headroom(x));
            target[base + x] = Math.max(-fall, Math.min(rise, clamp(delta, 48)));
            if (start[blocks - 1] == x) blocks--;
        }
    }

    private static float headroom(int distance) {
        return Math.max(0, Math.min(distance - 1, 0.75f * distance));
    }

    private static float clamp(float value, float limit) {
        return Math.max(-limit, Math.min(limit, value));
    }
}
