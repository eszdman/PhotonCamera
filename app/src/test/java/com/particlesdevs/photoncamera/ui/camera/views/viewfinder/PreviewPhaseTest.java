package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import org.junit.Test;
import com.particlesdevs.photoncamera.processing.microPipeline.MicroPipelineStream;
import com.particlesdevs.photoncamera.processing.microPipeline.PreviewStats;

import java.nio.ByteBuffer;
import java.util.Arrays;
import static org.junit.Assert.*;

public class PreviewPhaseTest {
    private static final long MS = 1_000_000L;
    private final PreviewPhase phase = new PreviewPhase();

    @Test public void phaseIsBoundedByRemainingTimeAndCadence() {
        assertEquals(0, phase.delayMillis(40*MS, 0, 0));
        assertEquals(15, phase.delayMillis(80*MS, 40*MS, 0));
        assertEquals(11, phase.delayMillis(120*MS, 80*MS, 4*MS));
        assertEquals(6, phase.delayMillis(136*MS, 120*MS, 0));
        assertEquals(0, phase.delayMillis(152*MS, 136*MS, 8*MS));
        assertEquals(0, phase.delayMillis(152*MS, 152*MS, 0));
        assertEquals(0, phase.delayMillis(500*MS, 152*MS, 0));
        phase.reset();
        assertEquals(0, phase.delayMillis(540*MS, 500*MS, 0));
    }

    @Test public void oneLateFrameDropsDelayAndOnlyStableRecoveryRestoresIt() {
        phase.delayMillis(40*MS, 0, 0);
        assertEquals(15, phase.delayMillis(80*MS, 40*MS, 0));
        assertEquals(0, phase.delayMillis(120*MS, 40*MS, 0));
        assertEquals(0, phase.delayMillis(160*MS, 120*MS, 0));
        assertEquals(0, phase.delayMillis(200*MS, 120*MS, 0));
        for (long t = 240; t < 360; t += 40) assertEquals(0, phase.delayMillis(t*MS, (t-40)*MS, 0));
        assertEquals(15, phase.delayMillis(360*MS, 320*MS, 0));
    }

    @Test public void gradesExactlyOneWholeCubePerMatchAndKeepsHistoryUngraded() {
        MicroPipelineStream.Correction[] work = new MicroPipelineStream.Correction[1];
        PreviewLutMailbox box = new PreviewLutMailbox(task -> work[0] = task, new PreviewStats());
        int[] bins = new int[PreviewCube.STATS];
        Arrays.fill(bins, 0, PreviewCube.HIST, 300);
        ByteBuffer out = ByteBuffer.allocateDirect(PreviewCube.BYTES);
        int[] calls = {0};
        MicroPipelineStream.PostLut look = cube -> {
            assertEquals(4 * 4913, cube.limit());
            assertEquals(0, cube.position());
            assertEquals(255, cube.get(4 * 16) & 255);
            calls[0]++;
            cube.put(4 * 16, (byte) 0);
            cube.put(4 * 16 + 2, (byte) 255);
            return true;
        };
        for (int i = 1; i <= 4; i++) {
            long t = i * 40 * MS;
            box.system(t, bins);
            work[0].run(look);
            assertEquals(i / 2, calls[0]);
            box.developed(t, bins);
            boolean selected = (i & 1) != 0;
            work[0].run(selected ? look : null);
            assertEquals(t, box.copyNewer(0, t, out));
            assertEquals(4 * 4913, out.remaining());
            assertEquals(selected ? 0 : 255, out.get(4 * 16) & 255);
            assertEquals(selected ? 255 : 0, out.get(4 * 16 + 2) & 255);
        }
        assertEquals(2, calls[0]);
    }

    @Test public void darkPairsStillPublishAfterTheMonitorLeavesTheFrame() {
        MicroPipelineStream.Correction[] work = new MicroPipelineStream.Correction[1];
        PreviewLutMailbox box = new PreviewLutMailbox(task -> work[0] = task, new PreviewStats());
        int[] dsp = new int[PreviewCube.STATS], raw = new int[PreviewCube.STATS];
        Arrays.fill(dsp, 0, PreviewCube.HIST, 300);
        Arrays.fill(raw, 0, PreviewCube.HIST, 300);
        ByteBuffer out = ByteBuffer.allocateDirect(PreviewCube.BYTES);
        box.system(40 * MS, dsp);
        box.developed(40 * MS, raw);
        work[0].run(null);
        assertEquals(40 * MS, box.copyNewer(0, 40 * MS, out));

        // Near-black system image (5th/50th/95th percentiles 3/4/8),
        // with a brighter developed frame (16/23/36). Neither is invalid.
        Arrays.fill(dsp, 0);
        Arrays.fill(raw, 0);
        for (int c = 0; c < 3; ++c) {
            int i = c * 256;
            dsp[i + 3] = raw[i + 16] = 19200;
            dsp[i + 4] = raw[i + 23] = 49920;
            dsp[i + 8] = raw[i + 36] = 7680;
        }
        Arrays.fill(dsp, PreviewCube.HIST, dsp.length, 0x040404);
        Arrays.fill(raw, PreviewCube.HIST, raw.length, 0x171717);
        for (int i = 2; i <= 30; ++i) {
            long t = i * 40 * MS;
            box.system(t, dsp);
            box.developed(t, raw);
            work[0].run(null);
            assertEquals(t, box.copyNewer(t - 40 * MS, t, out));
            assertEquals(PreviewCube.BYTES, out.remaining());
            assertEquals(23, out.get(4 * (1 + 17 + 289)) & 255, 1);
        }
        assertEquals(0, out.get(0));
        assertEquals(255, out.get(PreviewCube.BYTES - 4) & 255);
        // An invalid histogram must not bypass the checks through this fallback.
        dsp[4]++;
        box.system(1240 * MS, dsp);
        box.developed(1240 * MS, raw);
        work[0].run(null);
        assertEquals(1200 * MS, box.latest());
        assertEquals(0, box.copyNewer(0, 1600 * MS, out));
    }

    @Test public void fitsAreLatestOnlyAndNeverNeededToReadThePreviousResult() {
        MicroPipelineStream.Correction[] work = new MicroPipelineStream.Correction[1];
        PreviewLutMailbox box = new PreviewLutMailbox(task -> work[0] = task, new PreviewStats());
        int[] bins = new int[PreviewCube.STATS];
        Arrays.fill(bins, 300);
        ByteBuffer out = ByteBuffer.allocateDirect(PreviewCube.BYTES);
        box.developed(40*MS, bins);
        assertNull(work[0]);
        box.system(40*MS, bins);
        assertEquals(0, box.copyNewer(0, 40*MS, out));
        work[0].run(null);
        box.system(80*MS, bins);
        box.developed(80*MS, bins);
        assertEquals(40*MS, box.copyNewer(0, 80*MS, out));
        assertEquals(255, out.get(16*4) & 255);
        assertEquals(0, box.copyNewer(40*MS, 80*MS, out));
        box.developed(120*MS, bins);
        box.system(120*MS, bins);
        work[0].run(null);
        assertEquals(120*MS, box.latest());
        assertEquals(0, box.copyNewer(40*MS, 100*MS, out));
        assertEquals(120*MS, box.copyNewer(40*MS, 120*MS, out));
        assertEquals(0, box.copyNewer(0, 500*MS, out));
    }
}
