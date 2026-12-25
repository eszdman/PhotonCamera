package com.particlesdevs.photoncamera.capture;

import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;

import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.control.Gyro;

import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.*;

public class ZslCaptureTest {
    private final ZslCapture.Listener listener = mock(ZslCapture.Listener.class);
    private final Runnable abort = mock(Runnable.class);
    private final Runnable refill = mock(Runnable.class);
    private final ZslCapture capture = new ZslCapture(listener, abort, refill);
    private final ImageReader reader = mock(ImageReader.class);
    private final CameraCaptureSession session = mock(CameraCaptureSession.class);
    private final Handler handler = mock(Handler.class);
    private final CaptureRequest request = mock(CaptureRequest.class);

    @Test public void previewEvictsOldestAndRefillsWithoutClosingDrainedImages() {
        Image oldest = mock(Image.class), a = mock(Image.class), b = mock(Image.class);
        Image next = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(oldest, a, b, next);
        Settings settings = mock(Settings.class);
        when(settings.getActiveFrameCount()).thenReturn(2);
        try (MockedStatic<PhotonCamera> camera = mockStatic(PhotonCamera.class)) {
            camera.when(PhotonCamera::getSettings).thenReturn(settings);
            for (int i = 0; i < 3; i++) capture.onImageAvailable(reader, false);
            verify(oldest).close();
            capture.capturePreview(null, request);
            verify(listener).onCaptured(Arrays.asList(a, b), null, request, true);
            assertTrue(capture.awaitingRefill());
            capture.onImageAvailable(reader, false);
            verify(refill).run();
            assertFalse(capture.awaitingRefill());
            capture.clear();
            verify(next).close();
            verify(a, never()).close();
            verify(b, never()).close();
        }
    }

    @Test public void onDemandWaitsForBothStreamsAndIgnoresPreviousWatchdog() throws Exception {
        List<CaptureRequest> requests = Collections.singletonList(request);
        ArgumentCaptor<CameraCaptureSession.CaptureCallback> callbacks =
                ArgumentCaptor.forClass(CameraCaptureSession.CaptureCallback.class);
        ArgumentCaptor<Runnable> timers = ArgumentCaptor.forClass(Runnable.class);
        TotalCaptureResult first = mock(TotalCaptureResult.class), second = mock(TotalCaptureResult.class);
        Image a = mock(Image.class), b = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(a, b);
        try (MockedStatic<PhotonCamera> camera = mockStatic(PhotonCamera.class)) {
            Gyro gyro = mock(Gyro.class);
            camera.when(PhotonCamera::getGyro).thenReturn(gyro);
            capture.captureOnDemand(session, requests, handler);
            verify(session).captureBurst(eq(requests), callbacks.capture(), eq(handler));
            verify(handler).postDelayed(timers.capture(), eq(2200L));
            callbacks.getValue().onCaptureCompleted(session, request, first);
            verifyNoInteractions(listener);
            capture.onImageAvailable(reader, true);
            verify(listener).onCaptured(Collections.singletonList(a), first, request, false);

            capture.captureOnDemand(session, requests, handler);
            timers.getValue().run();
            callbacks.getValue().onCaptureCompleted(session, request, first);
            capture.onImageAvailable(reader, true);
            verifyNoMoreInteractions(listener);
            verify(session, times(2)).captureBurst(eq(requests), callbacks.capture(), eq(handler));
            callbacks.getValue().onCaptureCompleted(session, request, second);
            verify(listener).onCaptured(Collections.singletonList(b), second, request, false);
            verifyNoInteractions(abort);
        }
    }

    @Test public void timeoutWithoutResultsCancelsAndDropsLateImages() {
        capture.captureOnDemand(session, Collections.singletonList(request), handler);
        ArgumentCaptor<Runnable> timeout = ArgumentCaptor.forClass(Runnable.class);
        verify(handler).postDelayed(timeout.capture(), eq(2200L));
        timeout.getValue().run();
        Image late = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(late);
        capture.onImageAvailable(reader, true);
        verify(abort).run();
        verify(late).close();
        verifyNoInteractions(listener);
    }
}
