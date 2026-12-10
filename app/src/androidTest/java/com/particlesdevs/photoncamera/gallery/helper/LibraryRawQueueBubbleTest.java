package com.particlesdevs.photoncamera.gallery.helper;

import android.content.Intent;
import android.view.View;
import android.widget.TextView;

import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModelProvider;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.ui.GalleryActivity;

import androidx.fragment.app.Fragment;
import com.particlesdevs.photoncamera.gallery.ui.DeleteFeedback;
import com.particlesdevs.photoncamera.gallery.ui.fragments.ImageLibraryFragment;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class LibraryRawQueueBubbleTest {
    @Test public void imageViewerShowsNoReprocessingControlsWhileQueueRuns() {
        Intent viewer = new Intent(ApplicationProvider.getApplicationContext(), GalleryActivity.class);
        try (ActivityScenario<GalleryActivity> scenario = ActivityScenario.launch(viewer)) {
            scenario.onActivity(activity -> {
                org.junit.Assert.assertNotNull(activity.findViewById(R.id.gallery_grid_button));
                MutableLiveData<GalleryRawReprocessor.State> states = (MutableLiveData<GalleryRawReprocessor.State>)
                        new ViewModelProvider(activity).get(GalleryRawReprocessor.class).getState();
                states.setValue(new GalleryRawReprocessor.State(true, 2, 0, 0, 0, "frame.dng", null, null));
                org.junit.Assert.assertNull(activity.findViewById(R.id.library_raw_queue));
                for (String removed : new String[]{"gallery_reprocess_raw_button", "raw_queue_progress_container"}) {
                    int id = activity.getResources().getIdentifier(removed, "id", activity.getPackageName());
                    org.junit.Assert.assertNull(activity.findViewById(id));
                }
            });
        }
    }

    @Test public void deletionUsesSameBubbleAndDoesNotInterruptQueue() throws InterruptedException {
        Intent intent = new Intent(ApplicationProvider.getApplicationContext(), GalleryActivity.class)
                .setAction(Intent.ACTION_MAIN);
        try (ActivityScenario<GalleryActivity> scenario = ActivityScenario.launch(intent)) {
            CountDownLatch timeout = new CountDownLatch(1);
            scenario.onActivity(activity -> {
                Fragment host = activity.getSupportFragmentManager().findFragmentById(R.id.gallery_navigation_host);
                ImageLibraryFragment library =
                        (ImageLibraryFragment) host.getChildFragmentManager().getPrimaryNavigationFragment();
                library.handleImagesDeletedCallback(false); // No media operations.
                View bubble = activity.findViewById(R.id.library_raw_queue);
                assertEquals(View.VISIBLE, bubble.getVisibility());
                assertEquals(activity.getString(R.string.gallery_delete_failed),
                        ((TextView) bubble.findViewById(R.id.delete_feedback)).getText().toString());
                assertEquals(View.GONE, bubble.findViewById(R.id.queue_progress).getVisibility());
                ((MutableLiveData<GalleryRawReprocessor.State>) new ViewModelProvider(activity)
                        .get(GalleryRawReprocessor.class).getState()).setValue(
                        new GalleryRawReprocessor.State(true, 2, 0, 0, 0, "frame.dng", null, null));
                assertEquals(View.VISIBLE, bubble.findViewById(R.id.queue_progress).getVisibility());
                bubble.postDelayed(timeout::countDown,
                        DeleteFeedback.durationMillis(activity) + 100L);
            });
            org.junit.Assert.assertTrue(timeout.await(2, TimeUnit.MINUTES));
            scenario.onActivity(activity -> {
                assertEquals(View.GONE, activity.findViewById(R.id.delete_feedback).getVisibility());
                assertEquals(View.VISIBLE, activity.findViewById(R.id.library_raw_queue).getVisibility());
            });
        }
    }

    @Test public void runningQueueFloatsAbovePhotosOutsideDateHeader() {
        Intent intent = new Intent(ApplicationProvider.getApplicationContext(), GalleryActivity.class)
                .setAction(Intent.ACTION_MAIN);
        try (ActivityScenario<GalleryActivity> scenario = ActivityScenario.launch(intent)) {
            scenario.onActivity(activity -> {
                // Publish display states without starting native processing or writing any photos.
                MutableLiveData<GalleryRawReprocessor.State> states = (MutableLiveData<GalleryRawReprocessor.State>)
                        new ViewModelProvider(activity).get(GalleryRawReprocessor.class).getState();
                View bubble = activity.findViewById(R.id.library_raw_queue);
                assertEquals(activity.findViewById(R.id.image_grid_rv).getParent(), bubble.getParent());
                assertEquals(R.id.gallery_date_header,
                        ((androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams) bubble.getLayoutParams()).getAnchorId());
                GalleryRawReprocessor.State idle = states.getValue();
                assertEquals(View.GONE, bubble.getVisibility());
                states.setValue(new GalleryRawReprocessor.State(true, 3, 1, 1, 0, "frame.dng", null, null));
                assertEquals(View.VISIBLE, bubble.getVisibility());
                assertEquals(activity.getString(R.string.gallery_reprocess_queue_progress, 2, 3),
                        ((TextView) bubble.findViewById(R.id.queue_title)).getText().toString());
                assertEquals("frame.dng", ((TextView) bubble.findViewById(R.id.queue_file)).getText().toString());
                states.setValue(idle);
                assertEquals(View.GONE, bubble.getVisibility());
            });
        }
    }
}
