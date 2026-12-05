package com.particlesdevs.photoncamera.processing.processor;

import android.media.Image;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

public class RawVideoProcessorTest {
    @Test
    public void frameBeforeRecordingIsClosedWithoutReadingOrCountingIt() {
        // Exercise the idle processor without loading the native audio recorder on the host.
        RawVideoProcessor processor = mock(RawVideoProcessor.class, CALLS_REAL_METHODS);
        Image image = mock(Image.class);
        int count = RawVideoProcessor.videoCounter;

        processor.videoCycle(image);

        verify(image).close();
        verifyNoMoreInteractions(image);
        assertEquals(count, RawVideoProcessor.videoCounter);
    }
}
