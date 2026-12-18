package com.particlesdevs.photoncamera.ui.camera;

import android.view.View;

import org.junit.Test;

import java.util.ArrayDeque;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ZslShutterTest {
    private final View shutter = mock(View.class);
    private final ArrayDeque<Runnable> ui = new ArrayDeque<>();
    private boolean capturing;

    public ZslShutterTest() {
        when(shutter.post(any(Runnable.class))).thenAnswer(call -> ui.add(call.getArgument(0)));
    }

    private void requestActivation() {
        CameraUIViewImpl.postShutterState(shutter, true, () -> capturing);
    }

    @Test
    public void processingCallbacksCannotUnlockDuringMergeOrEncode() {
        capturing = true;
        requestActivation(); // Processing started
        ui.remove().run();
        requestActivation(); // Rendering finished, still encoding
        ui.remove().run();
        verify(shutter, times(2)).setActivated(false);
        verify(shutter, times(2)).setClickable(false);
        verify(shutter, never()).setClickable(true);

        capturing = false;
        requestActivation(); // Saver returned or capture aborted
        ui.remove().run();
        verify(shutter).setActivated(true);
        verify(shutter).setClickable(true);
    }

    @Test
    public void queuedActivationCannotUnlockNewShot() {
        requestActivation();
        capturing = true;
        ui.remove().run();
        verify(shutter).setActivated(false);
        verify(shutter).setClickable(false);
    }
}
