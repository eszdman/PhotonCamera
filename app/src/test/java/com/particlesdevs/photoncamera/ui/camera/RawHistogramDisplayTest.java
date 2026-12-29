package com.particlesdevs.photoncamera.ui.camera;

import org.junit.Test;
import java.util.ArrayDeque;
import java.util.Arrays;
import static org.junit.Assert.*;

public class RawHistogramDisplayTest {
    private final ArrayDeque<Runnable> main = new ArrayDeque<>();
    private int[][] shown;
    private final RawHistogramDisplay display = new RawHistogramDisplay(main::add, rgb -> shown = rgb);
    private final int[] counts = new int[768];

    @Test public void copiesBorrowedLinearCountsWithoutWaitingForDsp() {
        counts[0] = 7;
        counts[256 + 40] = 8;
        counts[767] = 9;
        display.accept(counts);
        Arrays.fill(counts, 0);
        main.remove().run();
        assertEquals(7, shown[0][0]);
        assertEquals(8, shown[1][40]);
        assertEquals(9, shown[2][255]);
    }

    @Test public void onlyLatestFramePendingAndDisplayedBinsStayStableUntilUiRuns() {
        display.accept(counts);
        main.remove().run();
        int[][] first = shown;
        for (int i = 1; i <= 100; i++) {
            counts[10] = i;
            display.accept(counts);
        }
        assertEquals(1, main.size());
        assertEquals(0, shown[0][10]);
        main.remove().run();
        assertSame(first, shown);
        assertEquals(100, shown[0][10]);
    }

    @Test public void retryAfterRejectedPost() {
        RawHistogramDisplay retry = new RawHistogramDisplay(r -> counts[0] != 0 && main.add(r), rgb -> shown = rgb);
        retry.accept(counts);
        counts[0] = 1;
        retry.accept(counts);
        main.remove().run();
        assertEquals(1, shown[0][0]);
    }
}
