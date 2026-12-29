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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.*;

public class ZslCaptureTest {
    private final ZslCapture.Listener listener = mock(ZslCapture.Listener.class);
    private final Runnable abort = mock(Runnable.class);
    private final Runnable refill = mock(Runnable.class);
    private final ZslCapture.PreviewTap tap = mock(ZslCapture.PreviewTap.class);
    private final ZslCapture capture = new ZslCapture(listener, abort, refill, tap);
    private final ImageReader reader = mock(ImageReader.class);
    private final CameraImageReader source = new CameraImageReader(reader);
    private final CameraCaptureSession session = mock(CameraCaptureSession.class);
    private final Handler handler = mock(Handler.class);
    private final CaptureRequest request = mock(CaptureRequest.class);

    @Test public void disabledAndDetachedScopesNeverTouchCameraMemory() {
        RawPreviewAnalyzer analyzer = new RawPreviewAnalyzer(new ZoomController());
        Image image = mock(Image.class);
        CaptureController.RawHistogramListener sink = mock(CaptureController.RawHistogramListener.class);
        analyzer.setSource(reader, mock(android.hardware.camera2.CameraCharacteristics.class), "0");
        analyzer.onPreviewImage(reader, image);
        analyzer.setListeners(sink, null);
        analyzer.onPreviewImage(mock(ImageReader.class), image);
        analyzer.setListeners(null, counts -> fail("Detached reader published a histogram"));
        analyzer.onPreviewImage(mock(ImageReader.class), image);
        analyzer.setListeners(null, null);
        analyzer.onPreviewImage(reader, image);
        analyzer.setListeners(sink, null);
        analyzer.detach();
        analyzer.onPreviewImage(reader, image);
        verifyNoInteractions(image, reader, handler, sink);
    }

    @Test public void previewEvictsOldestAndRefillsWithoutClosingDrainedImages() {
        Image oldest = mock(Image.class), a = mock(Image.class), b = mock(Image.class);
        Image next = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(oldest, a, b, next);
        Settings settings = mock(Settings.class);
        when(settings.getActiveFrameCount()).thenReturn(2);
        try (MockedStatic<PhotonCamera> camera = mockStatic(PhotonCamera.class)) {
            camera.when(PhotonCamera::getSettings).thenReturn(settings);
            for (int i = 0; i < 3; i++) capture.onImageAvailable(source, false);
            verify(oldest).close();
            capture.capturePreview(null, request);
            verify(listener).onCaptured(argThat(frames -> frames.size() == 2
                    && frames.get(0).image() == a && frames.get(1).image() == b), isNull(), eq(request), eq(true));
            assertTrue(capture.awaitingRefill());
            capture.onImageAvailable(source, false);
            verify(refill).run();
            assertFalse(capture.awaitingRefill());
            capture.clear();
            verify(next).close();
            for (Image image : Arrays.asList(oldest, a, b, next)) verify(tap).onPreviewImage(reader, image);
            verifyNoMoreInteractions(tap);
            verify(reader, times(4)).acquireNextImage();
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
            capture.captureOnDemand(source, session, requests, handler);
            verify(session).captureBurst(eq(requests), callbacks.capture(), eq(handler));
            verify(handler).postDelayed(timers.capture(), eq(2200L));
            callbacks.getValue().onCaptureCompleted(session, request, first);
            verifyNoInteractions(listener);
            capture.onImageAvailable(source, true);
            verify(listener).onCaptured(argThat(frames -> frames.size() == 1 && frames.get(0).image() == a),
                    eq(first), eq(request), eq(false));

            capture.captureOnDemand(source, session, requests, handler);
            timers.getValue().run();
            callbacks.getValue().onCaptureCompleted(session, request, first);
            capture.onImageAvailable(source, true);
            verifyNoMoreInteractions(listener);
            verify(session, times(2)).captureBurst(eq(requests), callbacks.capture(), eq(handler));
            callbacks.getValue().onCaptureCompleted(session, request, second);
            verify(listener).onCaptured(argThat(frames -> frames.size() == 1 && frames.get(0).image() == b),
                    eq(second), eq(request), eq(false));
            verifyNoInteractions(abort, tap);
        }
    }

    @Test public void retirementDuringPreviewDoesNotInvalidateOrRequeueBorrowedImage() throws Exception {
        Image image = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(image);
        CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertTrue(resume.await(5, TimeUnit.SECONDS));
            image.getWidth(); // still valid after retirement
            return null;
        }).when(tap).onPreviewImage(reader, image);
        FutureTask<Void> callback = new FutureTask<>(() -> capture.onImageAvailable(source, false), null);
        new Thread(callback).start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            source.retire();
            capture.finishOnClose();
            source.close();
            verify(reader, never()).close();
            verify(image, never()).close();
        } finally {
            resume.countDown();
        }
        callback.get(5, TimeUnit.SECONDS);
        verify(image).getWidth();
        verify(image).close();
        verify(reader).close();
        capture.capturePreview(null, request);
        verify(listener).onCaptured(Collections.emptyList(), null, request, true);
    }

    @Test public void teardownHandsOffPartialBurstOnceAndIgnoresLateResults() throws Exception {
        Image image = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(image);
        ArgumentCaptor<CameraCaptureSession.CaptureCallback> callback =
                ArgumentCaptor.forClass(CameraCaptureSession.CaptureCallback.class);
        ArgumentCaptor<Runnable> timer = ArgumentCaptor.forClass(Runnable.class);
        TotalCaptureResult result = mock(TotalCaptureResult.class);
        try (MockedStatic<PhotonCamera> camera = mockStatic(PhotonCamera.class)) {
            camera.when(PhotonCamera::getGyro).thenReturn(mock(Gyro.class));
            capture.captureOnDemand(source, session, Arrays.asList(request, request), handler);
            verify(session).captureBurst(anyList(), callback.capture(), eq(handler));
            verify(handler).postDelayed(timer.capture(), anyLong());
            callback.getValue().onCaptureCompleted(session, request, result);
            capture.onImageAvailable(source, true);
            source.retire();
            capture.finishOnClose();
            source.close();
            timer.getValue().run();
            callback.getValue().onCaptureCompleted(session, request, result);
            verify(reader, never()).close();
            verify(image, never()).close();
            ArgumentCaptor<List<CameraImageReader.Frame>> frames = ArgumentCaptor.captor();
            verify(listener).onCaptured(frames.capture(), eq(result), eq(request), eq(false));
            verifyNoMoreInteractions(listener);
            verifyNoInteractions(abort);
            frames.getValue().get(0).close();
            verify(image).close();
            verify(reader).close();
        }
    }

    @Test public void timeoutWithoutResultsCancelsAndDropsLateImages() {
        capture.captureOnDemand(source, session, Collections.singletonList(request), handler);
        ArgumentCaptor<Runnable> timeout = ArgumentCaptor.forClass(Runnable.class);
        verify(handler).postDelayed(timeout.capture(), eq(2200L));
        timeout.getValue().run();
        Image late = mock(Image.class);
        when(reader.acquireNextImage()).thenReturn(late);
        capture.onImageAvailable(source, true);
        verify(abort).run();
        verify(late).close();
        verifyNoInteractions(tap);
        verifyNoInteractions(listener);
    }
}
