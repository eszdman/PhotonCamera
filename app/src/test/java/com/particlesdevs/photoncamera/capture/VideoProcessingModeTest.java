package com.particlesdevs.photoncamera.capture;

import android.hardware.camera2.CaptureRequest;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class VideoProcessingModeTest {
    @Test
    public void autoAndUnknownValuesKeepTheRecordTemplate() {
        for (String value : new String[]{"auto", "unknown"}) {
            assertNull(CaptureController.videoDenoisingMode(value));
            assertNull(CaptureController.videoSharpnessMode(value));
        }
    }

    @Test
    public void denoisingSelectsNoiseReductionMode() {
        assertEquals(CaptureRequest.NOISE_REDUCTION_MODE_FAST, (int) CaptureController.videoDenoisingMode("quick"));
        assertEquals(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY, (int) CaptureController.videoDenoisingMode("best"));
        assertEquals(CaptureRequest.NOISE_REDUCTION_MODE_OFF, (int) CaptureController.videoDenoisingMode("off"));
    }

    @Test
    public void sharpnessSelectsEdgeMode() {
        assertEquals(CaptureRequest.EDGE_MODE_FAST, (int) CaptureController.videoSharpnessMode("quick"));
        assertEquals(CaptureRequest.EDGE_MODE_HIGH_QUALITY, (int) CaptureController.videoSharpnessMode("best"));
        assertEquals(CaptureRequest.EDGE_MODE_OFF, (int) CaptureController.videoSharpnessMode("off"));
    }
}
