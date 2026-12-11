package com.particlesdevs.photoncamera.gallery.ui.fragments;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;

import androidx.navigation.fragment.NavHostFragment;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.ui.DeleteFeedback;
import com.particlesdevs.photoncamera.gallery.ui.GalleryActivity;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ImageViewerDeleteFeedbackTest {
    @Test public void feedbackTimeoutDoesNotCrashAfterBubbleDetaches() throws InterruptedException {
        Intent intent = new Intent(ApplicationProvider.getApplicationContext(), GalleryActivity.class);
        int feedbackDuration = DeleteFeedback.durationMillis(ApplicationProvider.getApplicationContext());
        CountDownLatch timeoutPassed = new CountDownLatch(1);
        try (ActivityScenario<GalleryActivity> scenario = ActivityScenario.launch(intent)) {
            scenario.onActivity(activity -> {
                NavHostFragment host = (NavHostFragment) activity.getSupportFragmentManager()
                        .findFragmentById(R.id.gallery_navigation_host);
                ImageViewerFragment viewer = (ImageViewerFragment) host.getChildFragmentManager()
                        .getPrimaryNavigationFragment();
                View bubble = viewer.requireView().findViewById(R.id.viewer_delete_feedback);
                assertTrue(bubble.isAttachedToWindow());
                viewer.showDeleteFeedback("Image deleted");
                assertEquals(View.VISIBLE, bubble.getVisibility());

                // Force the window detachment to happen before onDestroyView.
                ((ViewGroup) bubble.getParent()).removeView(bubble);
                assertFalse(bubble.isAttachedToWindow());
                activity.getSupportFragmentManager().beginTransaction().remove(host).commitNow();
                assertNull(viewer.getView());

                // Drain the main queue past the original fade deadline.
                new Handler(Looper.getMainLooper()).postDelayed(timeoutPassed::countDown, feedbackDuration);
            });
            assertTrue(timeoutPassed.await(feedbackDuration + 5000L, TimeUnit.MILLISECONDS));
        }
    }
}
