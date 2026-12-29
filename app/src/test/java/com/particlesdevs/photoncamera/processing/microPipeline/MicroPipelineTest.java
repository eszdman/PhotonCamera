package com.particlesdevs.photoncamera.processing.microPipeline;

import android.content.SharedPreferences;
import android.content.SharedPreferences.OnSharedPreferenceChangeListener;

import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class MicroPipelineTest {
    private static final String KEY = "pref_tunable_autoexposurecurve_target";
    private final SharedPreferences prefs = mock(SharedPreferences.class);
    private final Map<String, Object> values = new HashMap<>();
    private final ArrayDeque<Runnable> worker = new ArrayDeque<>();
    private final MicroPipeline.Backend backend = mock(MicroPipeline.Backend.class);
    private final ByteBuffer linear = ByteBuffer.allocateDirect(8), rgba = ByteBuffer.allocateDirect(4);
    private final float[] matrix = new float[9], gains = new float[3];

    private MicroPipeline open() {
        doReturn(values).when(prefs).getAll();
        when(backend.create()).thenReturn(42L);
        when(backend.develop(42, linear, matrix, gains, 1, .1f, .2f, .003f, 0L, rgba)).thenReturn(true);
        return new MicroPipeline(prefs, worker::add, backend);
    }

    @Test public void postLutOnlyWritesAFullDirectCubeWhileAlive() {
        MicroPipeline pipeline = open();
        ByteBuffer cube = ByteBuffer.allocateDirect(4 * 4913);
        when(backend.applyPostLut(42L, cube)).thenReturn(true);
        assertTrue(pipeline.applyPostLut(cube));
        assertFalse(pipeline.applyPostLut(cube.asReadOnlyBuffer()));
        assertFalse(pipeline.applyPostLut(ByteBuffer.allocate(cube.limit())));
        cube.limit(cube.capacity() - 1);
        assertFalse(pipeline.applyPostLut(cube));
        cube.clear();
        pipeline.close();
        assertFalse(pipeline.applyPostLut(cube));
        verify(backend, times(1)).applyPostLut(anyLong(), any());
    }

    private boolean render(MicroPipeline pipeline) {
        return pipeline.render(linear, matrix, gains, 1, .1f, .2f, .003f, rgba);
    }

    private OnSharedPreferenceChangeListener registeredListener() {
        ArgumentCaptor<OnSharedPreferenceChangeListener> callback =
                ArgumentCaptor.forClass(OnSharedPreferenceChangeListener.class);
        verify(prefs).registerOnSharedPreferenceChangeListener(callback.capture());
        return callback.getValue();
    }

    @Test public void preparesAtOpenAndCoalescesChangesOutsideRender() {
        values.put(KEY, 120);
        when(backend.configure(eq(42L), any(String[].class))).thenReturn(true);
        try (MicroPipeline pipeline = open()) {
            OnSharedPreferenceChangeListener listener = registeredListener();
            verify(backend).configure(42, new String[]{KEY, "120"});
            assertTrue(render(pipeline));
            listener.onSharedPreferenceChanged(prefs, "unrelated");
            assertTrue(render(pipeline));
            verify(prefs).getAll();
            verify(backend).configure(42, new String[]{KEY, "120"});

            values.put(KEY, 145);
            listener.onSharedPreferenceChanged(prefs, KEY);
            listener.onSharedPreferenceChanged(prefs, "pref_tunable_new_field");
            assertEquals(1, worker.size());
            for (int i = 0; i < 32; i++) assertTrue(render(pipeline));
            verify(prefs).getAll(); // Neither listener nor rendering took a snapshot.
            worker.remove().run();
            verify(backend).configure(42, new String[]{KEY, "145"});
            values.clear();
            listener.onSharedPreferenceChanged(prefs, null);
            worker.remove().run();
            assertTrue(render(pipeline));
            assertTrue(render(pipeline));
            verify(backend).configure(42, new String[0]);
            verify(prefs, times(3)).getAll();
        }
    }

    @Test public void rejectionKeepsRenderingOnTheSameHandleUntilAnotherEdit() {
        values.put(KEY, 120);
        when(backend.configure(eq(42L), any(String[].class))).thenReturn(true, false, true);
        try (MicroPipeline pipeline = open()) {
            OnSharedPreferenceChangeListener listener = registeredListener();
            assertTrue(render(pipeline));
            values.put(KEY, "invalid");
            listener.onSharedPreferenceChanged(prefs, KEY);
            worker.remove().run();
            assertTrue(render(pipeline));
            assertTrue(render(pipeline));
            verify(backend).configure(42, new String[]{KEY, "invalid"});
            verify(prefs, times(2)).getAll();
            values.put(KEY, 105);
            listener.onSharedPreferenceChanged(prefs, KEY);
            worker.remove().run();
            assertTrue(render(pipeline));
            verify(backend).configure(42, new String[]{KEY, "105"});
            verify(backend).create();
            verify(backend, never()).destroy(anyLong());
        }
    }

    @Test public void editDuringConfigureIsNotLost() {
        try (MicroPipeline pipeline = open()) {
            OnSharedPreferenceChangeListener listener = registeredListener();
            listener.onSharedPreferenceChanged(prefs, KEY);
            when(backend.configure(42, new String[0])).thenAnswer(call -> {
                values.put(KEY, 101);
                listener.onSharedPreferenceChanged(prefs, KEY);
                return true;
            });
            worker.remove().run();
            assertEquals(1, worker.size());
            worker.remove().run();
            verify(backend).configure(42, new String[]{KEY, "101"});
        }
    }

    @Test public void closeIsFinalAndIdempotentEvenWithAPendingCallback() {
        MicroPipeline pipeline = open();
        OnSharedPreferenceChangeListener listener = registeredListener();
        listener.onSharedPreferenceChanged(prefs, KEY);
        pipeline.close();
        worker.remove().run();
        assertFalse(render(pipeline));
        pipeline.close();
        verify(prefs).unregisterOnSharedPreferenceChangeListener(listener);
        verify(prefs).getAll();
        verify(backend).configure(42, new String[0]);
        verify(backend).create();
        verify(backend).destroy(42);
        verifyNoMoreInteractions(backend);
    }

    @Test public void failedCreationDoesNotLeakListenerOrDestroyZero() {
        when(backend.create()).thenReturn(0L);
        assertThrows(IllegalStateException.class, () -> new MicroPipeline(prefs, worker::add, backend));
        verifyNoInteractions(prefs);
        verify(backend, never()).destroy(anyLong());
    }

    @Test public void failedInitialSnapshotReleasesStream() {
        when(backend.create()).thenReturn(42L);
        when(prefs.getAll()).thenThrow(new IllegalStateException());
        assertThrows(IllegalStateException.class, () -> new MicroPipeline(prefs, worker::add, backend));
        OnSharedPreferenceChangeListener listener = registeredListener();
        verify(prefs).unregisterOnSharedPreferenceChangeListener(listener);
        verify(backend).destroy(42L);
    }
}
