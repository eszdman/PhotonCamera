package com.particlesdevs.photoncamera.capture;

import android.media.CamcorderProfile;
import android.util.Size;
import android.media.MediaRecorder;
import com.particlesdevs.photoncamera.api.CameraEventsListener;
import java.lang.reflect.Field;

import org.junit.Test;
import org.mockito.MockedStatic;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

public class VideoRecordingFallbackTest {
    @Test
    public void missingPhysicalCameraProfileDoesNotRequestHighQuality() {
        try (MockedStatic<CamcorderProfile> profiles = mockStatic(CamcorderProfile.class)) {
            assertNull(CaptureController.resolveVideoProfile(5, "1920x1080"));
            profiles.verify(() -> CamcorderProfile.get(5, CamcorderProfile.QUALITY_HIGH), never());
        }
    }

    @Test
    public void brokenAdvertisedProfileFallsBackToNextQuality() {
        CamcorderProfile fallback = mock(CamcorderProfile.class);
        try (MockedStatic<CamcorderProfile> profiles = mockStatic(CamcorderProfile.class)) {
            profiles.when(() -> CamcorderProfile.hasProfile(5, CamcorderProfile.QUALITY_1080P)).thenReturn(true);
            profiles.when(() -> CamcorderProfile.get(5, CamcorderProfile.QUALITY_1080P)).thenThrow(new RuntimeException());
            profiles.when(() -> CamcorderProfile.hasProfile(5, CamcorderProfile.QUALITY_720P)).thenReturn(true);
            profiles.when(() -> CamcorderProfile.get(5, CamcorderProfile.QUALITY_720P)).thenReturn(fallback);
            assertSame(fallback, CaptureController.resolveVideoProfile(5, "1920x1080"));
        }
    }

    @Test
    public void profilelessCameraUsesAdvertisedRecorderSizes() {
        Size hd = size(1280, 720);
        Size vga = size(640, 480);
        Size[] outputs = {vga, hd};
        assertSame(hd, CaptureController.selectRecorderSize(size(1280, 720), outputs, null));
        assertSame(hd, CaptureController.selectRecorderSize(size(1920, 1080), outputs, null));
        assertSame(vga, CaptureController.selectRecorderSize(size(320, 240), outputs, null));
        assertNull(CaptureController.selectRecorderSize(hd, null, null));
    }

    @Test
    public void stopBeforeSetupCreatedAFileResetsOnceAndDoesNotScan() throws Exception {
        CaptureController controller = mock(CaptureController.class, CALLS_REAL_METHODS);
        CameraEventsListener events = mock(CameraEventsListener.class);
        MediaRecorder recorder = mock(MediaRecorder.class);
        Field listenerField = CaptureController.class.getDeclaredField("cameraEventsListener");
        listenerField.setAccessible(true);
        listenerField.set(controller, events);
        Field recorderField = CaptureController.class.getDeclaredField("mMediaRecorder");
        recorderField.setAccessible(true);
        recorderField.set(controller, recorder);
        controller.mIsRecordingVideo = true;
        controller.VideoEnd();
        controller.VideoEnd();
        assertFalse(controller.mIsRecordingVideo);
        verify(recorder).reset();
        verify(events).onVideoRecordingStopped();
        verifyNoMoreInteractions(recorder, events);
    }

    private static Size size(int width, int height) {
        Size size = mock(Size.class);
        when(size.getWidth()).thenReturn(width);
        when(size.getHeight()).thenReturn(height);
        return size;
    }
}
