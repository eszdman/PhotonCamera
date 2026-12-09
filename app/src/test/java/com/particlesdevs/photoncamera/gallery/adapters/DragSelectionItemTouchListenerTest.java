package com.particlesdevs.photoncamera.gallery.adapters;

import android.content.Context;
import android.content.res.Resources;
import android.util.DisplayMetrics;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import androidx.recyclerview.widget.RecyclerView;
import org.junit.Test;
import org.mockito.MockedConstruction;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class DragSelectionItemTouchListenerTest {
    private MotionEvent event(int action) {
        MotionEvent event = mock(MotionEvent.class);
        when(event.getActionMasked()).thenReturn(action);
        when(event.getX()).thenReturn(100f);
        when(event.getY()).thenReturn(100f);
        return event;
    }

    @Test public void longPressOwnsReleaseAndDispatchesSkippedPositions() {
        GestureDetector.OnGestureListener[] gestures = new GestureDetector.OnGestureListener[1];
        try (MockedConstruction<GestureDetector> detector = mockConstruction(GestureDetector.class,
                (mock, context) -> gestures[0] = (GestureDetector.OnGestureListener) context.arguments().get(1))) {
            Context context = mock(Context.class);
            Resources resources = mock(Resources.class);
            DisplayMetrics metrics = new DisplayMetrics();
            metrics.density = 1f;
            when(context.getResources()).thenReturn(resources);
            when(resources.getDisplayMetrics()).thenReturn(metrics);
            RecyclerView recycler = mock(RecyclerView.class);
            View child = mock(View.class);
            when(recycler.findChildViewUnder(anyFloat(), anyFloat())).thenReturn(child);
            when(recycler.getChildAdapterPosition(child)).thenReturn(1);
            when(recycler.getHeight()).thenReturn(500);
            DragSelectionItemTouchListener.Callback callback = mock(DragSelectionItemTouchListener.Callback.class);
            when(callback.onSelectionStarted(1)).thenReturn(true);
            DragSelectionItemTouchListener listener = new DragSelectionItemTouchListener(context, callback);

            assertFalse(listener.onInterceptTouchEvent(recycler, event(MotionEvent.ACTION_DOWN)));
            gestures[0].onLongPress(event(MotionEvent.ACTION_DOWN));
            assertTrue(listener.onInterceptTouchEvent(recycler, event(MotionEvent.ACTION_UP)));
            verify(callback, times(1)).onSelectionStarted(1);
            verify(callback, never()).onSelectionRange(anyInt(), anyInt());

            listener.onInterceptTouchEvent(recycler, event(MotionEvent.ACTION_DOWN));
            gestures[0].onLongPress(event(MotionEvent.ACTION_DOWN));
            when(recycler.getChildAdapterPosition(child)).thenReturn(7);
            assertTrue(listener.onInterceptTouchEvent(recycler, event(MotionEvent.ACTION_MOVE)));
            verify(callback).onSelectionRange(1, 7);
            listener.onTouchEvent(recycler, event(MotionEvent.ACTION_MOVE));
            verify(callback, times(1)).onSelectionRange(1, 7);
            listener.onTouchEvent(recycler, event(MotionEvent.ACTION_CANCEL));
            assertFalse(listener.onInterceptTouchEvent(recycler, event(MotionEvent.ACTION_UP)));

            listener.onInterceptTouchEvent(recycler, event(MotionEvent.ACTION_DOWN));
            listener.finish();
            gestures[0].onLongPress(event(MotionEvent.ACTION_DOWN));
            verify(callback, never()).onSelectionStarted(7);
        }
    }
}
