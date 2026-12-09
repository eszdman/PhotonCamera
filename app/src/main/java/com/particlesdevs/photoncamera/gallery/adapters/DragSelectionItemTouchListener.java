package com.particlesdevs.photoncamera.gallery.adapters;

import android.content.Context;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;

import androidx.recyclerview.widget.RecyclerView;

/** Owns the entire gesture after a long press, including its final release. */
public class DragSelectionItemTouchListener extends RecyclerView.SimpleOnItemTouchListener {
    public interface Callback {
        /** Return false for non-selectable rows such as date headers. */
        boolean onSelectionStarted(int position);
        void onSelectionRange(int fromPosition, int toPosition);
    }

    private final GestureDetector detector;
    private final Callback callback;
    private final int edgeSize;
    private final int scrollStep;
    private RecyclerView recyclerView;
    private boolean active;
    private boolean pointerDown;
    private int previousPosition = RecyclerView.NO_POSITION;
    private float pointerX;
    private float pointerY;

    private final Runnable autoScroll = new Runnable() {
        @Override public void run() {
            if (!active || recyclerView == null || !recyclerView.isAttachedToWindow()) return;
            int direction = scrollDirection();
            if (direction == 0 || !recyclerView.canScrollVertically(direction)) return;
            recyclerView.scrollBy(0, direction * scrollStep);
            selectUnderPointer();
            recyclerView.postOnAnimation(this);
        }
    };

    public DragSelectionItemTouchListener(Context context, Callback callback) {
        this.callback = callback;
        edgeSize = Math.round(48 * context.getResources().getDisplayMetrics().density);
        scrollStep = Math.round(12 * context.getResources().getDisplayMetrics().density);
        detector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }

            @Override public void onLongPress(MotionEvent event) {
                if (!pointerDown || active) return;
                int position = positionUnderPointer();
                if (position == RecyclerView.NO_POSITION || !callback.onSelectionStarted(position)) return;
                active = true;
                previousPosition = position;
                recyclerView.stopScroll();
                // Keep the app bar/ancestors from stealing a selection drag.
                if (recyclerView.getParent() != null) {
                    recyclerView.getParent().requestDisallowInterceptTouchEvent(true);
                }
                recyclerView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            }
        });
    }

    @Override public boolean onInterceptTouchEvent(RecyclerView view, MotionEvent event) {
        recyclerView = view;
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            finish();
            pointerDown = true;
        } else if (event.getActionMasked() == MotionEvent.ACTION_UP
                || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            pointerDown = false;
        }
        updatePointer(event);
        if (active) {
            // Do not return false on UP: that lets the card's click toggle the
            // long-pressed image a second time. Interception cancels that click.
            handleSelectionEvent(event);
            return event.getActionMasked() != MotionEvent.ACTION_CANCEL;
        }
        detector.onTouchEvent(event);
        return active;
    }

    @Override public void onTouchEvent(RecyclerView view, MotionEvent event) {
        updatePointer(event);
        handleSelectionEvent(event);
    }

    private void handleSelectionEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                if (!active) return;
                selectUnderPointer();
                recyclerView.removeCallbacks(autoScroll);
                if (scrollDirection() != 0) recyclerView.postOnAnimation(autoScroll);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_POINTER_UP:
                finish();
                break;
            default:
                break;
        }
    }

    private void updatePointer(MotionEvent event) {
        pointerX = event.getX();
        pointerY = event.getY();
    }

    private int positionUnderPointer() {
        if (recyclerView == null) return RecyclerView.NO_POSITION;
        View child = recyclerView.findChildViewUnder(pointerX, pointerY);
        return child == null ? RecyclerView.NO_POSITION : recyclerView.getChildAdapterPosition(child);
    }

    private void selectUnderPointer() {
        int position = positionUnderPointer();
        if (position == RecyclerView.NO_POSITION || position == previousPosition) return;
        callback.onSelectionRange(previousPosition, position);
        previousPosition = position;
    }

    private int scrollDirection() {
        if (pointerY < edgeSize) return -1;
        if (pointerY > recyclerView.getHeight() - edgeSize) return 1;
        return 0;
    }

    /** Also called when the fragment's view is destroyed. */
    public void finish() {
        pointerDown = false;
        active = false;
        previousPosition = RecyclerView.NO_POSITION;
        if (recyclerView != null) {
            recyclerView.removeCallbacks(autoScroll);
            if (recyclerView.getParent() != null) {
                recyclerView.getParent().requestDisallowInterceptTouchEvent(false);
            }
        }
    }
}
