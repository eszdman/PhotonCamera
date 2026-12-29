package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import org.junit.Test;
import static org.junit.Assert.*;

public class PreviewLutPairsTest {
    private final PreviewLutPairs pairs = new PreviewLutPairs();
    private final int[] bins = new int[PreviewCube.STATS];
    private final int[] source = new int[bins.length], target = new int[bins.length];

    @Test public void usesDevelopedNotLinearAndDoesNotBorrowPastCallback() {
        bins[bins.length - 1] = 0x102030;
        bins[767] = 123;
        pairs.developed(100, bins);
        bins[bins.length - 1] = 0x405060;
        bins[767] = 456;
        pairs.dsp(99, bins);
        assertEquals(0, pairs.take(101, source, target));
        pairs.dsp(100, bins);
        bins[767] = 789;
        assertEquals(100, pairs.take(101, source, target));
        assertEquals(0x102030, target[bins.length - 1]);
        assertEquals(0x405060, source[bins.length - 1]);
        assertEquals(456, source[767]);
        assertEquals(123, target[767]);
        assertEquals(0, pairs.take(102, source, target));
    }

    @Test public void acceptsEitherOrderButNeverFutureOlderOrUnmatched() {
        pairs.dsp(0, bins);
        pairs.developed(0, bins);
        assertEquals(0, pairs.take(1, source, target));
        pairs.dsp(4, bins);
        pairs.dsp(5, bins);
        pairs.developed(5, bins);
        pairs.developed(4, bins);
        assertEquals(0, pairs.take(3, source, target));
        assertEquals(5, pairs.take(6, source, target));
        pairs.developed(3, bins);
        pairs.dsp(3, bins);
        assertEquals(0, pairs.take(6, source, target));
    }

    @Test public void boundedHistoryAndResetOnReaderReplacement() {
        for (int i = 1; i <= 10; ++i) pairs.developed(i, bins);
        pairs.dsp(2, bins);
        assertEquals(0, pairs.take(10, source, target));
        pairs.dsp(9, bins);
        assertEquals(9, pairs.take(10, source, target));
        pairs.reset();
        pairs.dsp(10, bins);
        assertEquals(0, pairs.take(10, source, target));
        pairs.dsp(1, bins);
        pairs.developed(1, bins);
        assertEquals(1, pairs.take(1, source, target));
    }

    @Test public void noRawDoesNotTriggerAnalysis() {
        PreviewCorrection hidden = new PreviewCorrection();
        assertFalse(hidden.needsAnalysis());
        assertNull(hidden.onRawHistogram(1, bins, null, 0, false));
        assertFalse(hidden.needsAnalysis());
        int before = hidden.generation();
        hidden.onRawReset();
        assertNotEquals(before, hidden.generation());
        assertFalse(hidden.needsAnalysis());
    }
}
