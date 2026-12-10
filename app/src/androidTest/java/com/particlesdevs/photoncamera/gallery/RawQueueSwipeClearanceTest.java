package com.particlesdevs.photoncamera.gallery;

import android.content.Intent;
import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;

import androidx.core.view.ViewCompat;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.databinding.FragmentGalleryImageLibraryBinding;
import com.particlesdevs.photoncamera.gallery.ui.GalleryActivity;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class RawQueueSwipeClearanceTest {
    @Test public void optionalGapOnlyOpensOnUnconsumedTouchAndSurvivesHide() {
        Intent intent = new Intent(ApplicationProvider.getApplicationContext(), GalleryActivity.class)
                .setAction(Intent.ACTION_MAIN);
        try (ActivityScenario<GalleryActivity> scenario = ActivityScenario.launch(intent)) {
            scenario.onActivity(activity -> {
                FragmentGalleryImageLibraryBinding binding = FragmentGalleryImageLibraryBinding.inflate(
                        LayoutInflater.from(activity));
                binding.executePendingBindings();
                View root = binding.getRoot();
                View bubble = root.findViewById(R.id.library_raw_queue);
                RecyclerView grid = binding.imageGridRv;
                float density = activity.getResources().getDisplayMetrics().density;
                int width = Math.round(390 * density), height = Math.round(800 * density);
                layout(root, width, height);
                int originalTop = grid.getTop();
                bubble.setVisibility(View.VISIBLE);
                layout(root, width, height);
                assertEquals(originalTop, grid.getTop());
                assertEquals(0f, grid.getTranslationY(), 0f);
                assertTrue(bubble.getWidth() > 264 * density && bubble.getWidth() < width);

                grid.startNestedScroll(ViewCompat.SCROLL_AXIS_VERTICAL, ViewCompat.TYPE_NON_TOUCH);
                grid.dispatchNestedScroll(0, 0, 0, -height, null, ViewCompat.TYPE_NON_TOUCH, new int[2]);
                assertEquals(0f, grid.getTranslationY(), 0f);
                grid.stopNestedScroll(ViewCompat.TYPE_NON_TOUCH);
                grid.startNestedScroll(ViewCompat.SCROLL_AXIS_VERTICAL, ViewCompat.TYPE_TOUCH);
                grid.dispatchNestedScroll(0, -40, 0, 0, null, ViewCompat.TYPE_TOUCH, new int[2]);
                assertEquals(0f, grid.getTranslationY(), 0f);
                int[] consumed = new int[2];
                grid.dispatchNestedScroll(0, 0, 0, -height, null, ViewCompat.TYPE_TOUCH, consumed);
                int gap = Math.round(grid.getTranslationY());
                assertTrue(gap >= bubble.getHeight() && gap < height);
                assertEquals(-gap, consumed[1]);
                bubble.setVisibility(View.GONE);
                layout(root, width, height);
                assertEquals(originalTop + gap, Math.round(grid.getY()));

                int partial = gap / 2;
                grid.dispatchNestedPreScroll(0, partial, consumed, null, ViewCompat.TYPE_TOUCH);
                assertEquals(partial, consumed[1]);
                assertEquals(gap - partial, Math.round(grid.getTranslationY()));
                grid.dispatchNestedScroll(0, 0, 0, -height, null, ViewCompat.TYPE_TOUCH, new int[2]);
                assertEquals(gap - partial, Math.round(grid.getTranslationY()));
                grid.dispatchNestedPreScroll(0, gap - partial, consumed, null, ViewCompat.TYPE_TOUCH);
                grid.dispatchNestedScroll(0, 0, 0, -height, null, ViewCompat.TYPE_TOUCH, new int[2]);
                assertEquals(originalTop, Math.round(grid.getY()));
                grid.stopNestedScroll(ViewCompat.TYPE_TOUCH);
            });
        }
    }

    @Test public void fingerDragRevealsTilesThenScrollsAwayIdleBackdrop() {
        Intent intent = new Intent(ApplicationProvider.getApplicationContext(), GalleryActivity.class)
                .setAction(Intent.ACTION_MAIN);
        try (ActivityScenario<GalleryActivity> scenario = ActivityScenario.launch(intent)) {
            scenario.onActivity(activity -> {
                FragmentGalleryImageLibraryBinding binding = FragmentGalleryImageLibraryBinding.inflate(
                        LayoutInflater.from(activity));
                binding.executePendingBindings();
                View root = binding.getRoot();
                RecyclerView grid = binding.imageGridRv;
                View bubble = binding.libraryRawQueue.getRoot();
                float dp = activity.getResources().getDisplayMetrics().density;
                int width = Math.round(390 * dp), height = Math.round(800 * dp);
                activity.addContentView(root, new ViewGroup.LayoutParams(width, height));
                grid.setLayoutManager(new GridLayoutManager(activity, 3));
                grid.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                    @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
                        View tile = new View(parent.getContext());
                        tile.setLayoutParams(new RecyclerView.LayoutParams(-1, Math.round(96 * dp)));
                        return new RecyclerView.ViewHolder(tile) {};
                    }
                    @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {}
                    @Override public int getItemCount() { return 90; }
                });
                layout(root, width, height);
                int[] first = new int[2];
                grid.getChildAt(0).getLocationInWindow(first);
                bubble.setVisibility(View.VISIBLE);
                layout(root, width, height);
                swipe(root, width / 2f, 320 * dp, 520 * dp);
                grid.stopScroll();
                int[] revealed = new int[2];
                grid.getChildAt(0).getLocationInWindow(revealed);
                assertTrue(revealed[1] >= first[1] + bubble.getHeight());
                bubble.setVisibility(View.GONE);
                layout(root, width, height);
                int[] idle = new int[2];
                grid.getChildAt(0).getLocationInWindow(idle);
                assertEquals(revealed[1], idle[1]);
                // Travel far enough to close both the revealed gap and the collapsible date
                // header before checking that the same gesture continues into the photo rows.
                swipe(root, width / 2f, 700 * dp, 160 * dp);
                grid.stopScroll();
                assertEquals(0f, grid.getTranslationY(), 0f);
                assertTrue(grid.canScrollVertically(-1)); // Remainder reached the photos.
                swipe(root, width / 2f, 165 * dp, 765 * dp);
                grid.stopScroll();
                assertTrue(!grid.canScrollVertically(-1));
                assertEquals(0f, grid.getTranslationY(), 0f);
            });
        }
    }

    private static void swipe(View root, float x, float from, float to) {
        long start = SystemClock.uptimeMillis();
        for (int step = 0; step <= 17; step++) {
            int action = step == 0 ? MotionEvent.ACTION_DOWN
                    : step == 17 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            MotionEvent event = MotionEvent.obtain(start, start + step * 24L, action, x,
                    from + (to - from) * Math.min(step, 16) / 16f, 0);
            root.dispatchTouchEvent(event);
            event.recycle();
        }
    }

    private static void layout(View root, int width, int height) {
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);
    }
}
