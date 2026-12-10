package com.particlesdevs.photoncamera.gallery.ui;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.coordinatorlayout.widget.CoordinatorLayout;
import androidx.core.view.ViewCompat;

import com.particlesdevs.photoncamera.R;

/** Lets a pull past the first row reveal the floating queue without adding a grid row. */
public final class RawQueueScrollLayout extends CoordinatorLayout {
    private final int maxBubbleWidth;
    private int clearance;

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        // Material's scrolling-view behavior resets translation when the header is measured.
        // Restore the user-owned clearance before this layout is drawn or hit-tested.
        View grid = findViewById(R.id.image_grid_rv);
        grid.setTranslationY(clearance);
    }

    public RawQueueScrollLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
        maxBubbleWidth = Math.round(440 * getResources().getDisplayMetrics().density);
    }

    @Override public void onMeasureChild(@NonNull View child, int parentWidthMeasureSpec,
            int widthUsed, int parentHeightMeasureSpec, int heightUsed) {
        if (child.getId() == R.id.library_raw_queue) {
            LayoutParams lp = (LayoutParams) child.getLayoutParams();
            int available = MeasureSpec.getSize(parentWidthMeasureSpec) - getPaddingLeft()
                    - getPaddingRight() - lp.leftMargin - lp.rightMargin - widthUsed;
            widthUsed += Math.max(0, available - maxBubbleWidth);
        }
        super.onMeasureChild(child, parentWidthMeasureSpec, widthUsed, parentHeightMeasureSpec, heightUsed);
    }

    @Override public boolean onStartNestedScroll(@NonNull View child, @NonNull View target,
            int axes, int type) {
        boolean accepted = super.onStartNestedScroll(child, target, axes, type);
        return accepted || (target.getId() == R.id.image_grid_rv && (axes & ViewCompat.SCROLL_AXIS_VERTICAL) != 0);
    }

    @Override public void onNestedPreScroll(@NonNull View target, int dx, int dy,
            @NonNull int[] consumed, int type) {
        // Close the existing clearance before collapsing the date header or scrolling rows.
        int close = target.getId() == R.id.image_grid_rv && dy > 0
                ? Math.min(dy, clearance) : 0;
        if (close > 0) {
            clearance -= close;
            target.setTranslationY(clearance);
        }
        super.onNestedPreScroll(target, dx, dy - close, consumed, type);
        consumed[1] += close;
    }

    @Override public void onNestedScroll(@NonNull View target, int dxConsumed, int dyConsumed,
            int dxUnconsumed, int dyUnconsumed, int type, @NonNull int[] consumed) {
        int before = consumed[1];
        super.onNestedScroll(target, dxConsumed, dyConsumed, dxUnconsumed, dyUnconsumed, type, consumed);
        int remainder = dyUnconsumed - (consumed[1] - before);
        if (type != ViewCompat.TYPE_TOUCH || target.getId() != R.id.image_grid_rv || remainder >= 0) return;
        View bubble = findViewById(R.id.library_raw_queue);
        // Visibility gates expansion only. Hiding the bubble must never retract the user's gap.
        if (bubble.getVisibility() != VISIBLE || bubble.getHeight() == 0
                || bubble.findViewById(R.id.queue_title).getVisibility() != VISIBLE) return;
        int limit = bubble.getHeight() + Math.round(2 * bubble.getTranslationY());
        int open = Math.min(-remainder, limit - clearance);
        if (open > 0) {
            clearance += open;
            target.setTranslationY(clearance);
            consumed[1] -= open;
        }
    }
}
