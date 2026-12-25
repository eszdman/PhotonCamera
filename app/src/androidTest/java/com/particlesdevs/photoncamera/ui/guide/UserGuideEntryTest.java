package com.particlesdevs.photoncamera.ui.guide;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.MediaStore;
import android.widget.TextView;

import androidx.preference.Preference;
import androidx.preference.PreferenceScreen;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import androidx.viewpager2.widget.ViewPager2;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.ui.settings.SettingsActivity;
import com.particlesdevs.photoncamera.ui.settings.SettingsActivity.SettingsFragment;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class UserGuideEntryTest {
    private final Context context = ApplicationProvider.getApplicationContext();
    private final SharedPreferences prefs = context.getSharedPreferences("user_guide", Context.MODE_PRIVATE);
    private final Intent launcher = new Intent(Intent.ACTION_MAIN);
    private Boolean previous;

    @Before public void resetGuideChoice() {
        previous = (Boolean) prefs.getAll().get("show_on_startup");
        prefs.edit().remove("show_on_startup").apply();
    }

    @After public void restoreGuideChoice() {
        // The instrumentation process may be killed as soon as the last test returns.
        SharedPreferences.Editor restore = prefs.edit();
        if (previous == null) restore.remove("show_on_startup");
        else restore.putBoolean("show_on_startup", previous);
        assertTrue(restore.commit());
    }

    @Test public void onlyUnlockedLauncherStartsShowByDefaultUntilSkipped() {
        assertTrue(UserGuidePreferences.shouldShowOnStartup(context, launcher, false));
        assertFalse(UserGuidePreferences.shouldShowOnStartup(context, launcher, true));
        // Crash recovery and in-app restarts use an explicit intent without an action.
        assertFalse(UserGuidePreferences.shouldShowOnStartup(context, new Intent(), false));
        for (String action : new String[]{MediaStore.ACTION_IMAGE_CAPTURE, MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA,
                MediaStore.ACTION_IMAGE_CAPTURE_SECURE, MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE}) {
            assertFalse(action, UserGuidePreferences.shouldShowOnStartup(context, new Intent(action), false));
        }
        assertTrue(UserGuidePreferences.shouldShowOnStartup(context, launcher, false));
        UserGuidePreferences.skip(context);
        assertFalse(prefs.getBoolean("show_on_startup", true));
        assertFalse(UserGuidePreferences.shouldShowOnStartup(context, launcher, false));
    }

    @Test public void closingWithoutSkipLeavesTheGuideEnabled() {
        try (ActivityScenario<UserGuideActivity> scenario = ActivityScenario.launch(UserGuideActivity.class)) {
            scenario.onActivity(activity -> {
                assertFalse(activity.findViewById(R.id.guide_skip).isEnabled());
                activity.finish();
            });
        }
        assertTrue(UserGuidePreferences.shouldShowOnStartup(context, launcher, false));
    }

    @Test public void onlyAnExplicitSkipAfterTheCountdownOptsOut() throws InterruptedException {
        CountDownLatch unlocked = new CountDownLatch(1);
        try (ActivityScenario<UserGuideActivity> scenario = ActivityScenario.launch(UserGuideActivity.class)) {
            scenario.onActivity(activity -> {
                TextView skip = activity.findViewById(R.id.guide_skip);
                assertFalse(skip.isEnabled());
                skip.performClick(); // Even a programmatic click must respect the deadline.
                assertFalse(activity.isFinishing());
                ViewPager2 pager = activity.findViewById(R.id.guide_pager);
                pager.setCurrentItem(pager.getAdapter().getItemCount() - 1, false);
                assertFalse(activity.findViewById(R.id.guide_next).isEnabled());
                skip.postDelayed(unlocked::countDown, 5100);
            });
            assertTrue(unlocked.await(8, TimeUnit.SECONDS));
            assertTrue(UserGuidePreferences.shouldShowOnStartup(context, launcher, false));
            scenario.recreate();
            scenario.onActivity(activity -> {
                ViewPager2 pager = activity.findViewById(R.id.guide_pager);
                assertEquals(pager.getAdapter().getItemCount() - 1, pager.getCurrentItem());
                TextView finish = activity.findViewById(R.id.guide_next);
                assertEquals(context.getString(R.string.guide_skip), finish.getText().toString());
                assertTrue(finish.isEnabled());
                finish.performClick();
            });
        }
        assertFalse(UserGuidePreferences.shouldShowOnStartup(context, launcher, false));
    }

    @Test public void replayCoversCameraAndGalleryThroughBatchReprocessing() {
        int[] pages = {R.array.guide_capture, R.array.guide_frame, R.array.guide_manual,
                R.array.guide_double_wheel, R.array.guide_craw, R.array.guide_speed,
                R.array.guide_viewer, R.array.guide_library, R.array.guide_batch};
        Intent replay = new Intent(context, UserGuideActivity.class)
                .putExtra(UserGuideActivity.EXTRA_REPLAY, true);
        try (ActivityScenario<UserGuideActivity> scenario = ActivityScenario.launch(replay)) {
            for (int i = 0; i < pages.length; i++) {
                int index = i;
                scenario.onActivity(activity -> {
                    ViewPager2 pager = activity.findViewById(R.id.guide_pager);
                    assertEquals(pages.length, pager.getAdapter().getItemCount());
                    pager.setCurrentItem(index, false);
                });
                InstrumentationRegistry.getInstrumentation().waitForIdleSync();
                scenario.onActivity(activity -> {
                    ViewPager2 pager = activity.findViewById(R.id.guide_pager);
                    androidx.recyclerview.widget.RecyclerView list =
                            (androidx.recyclerview.widget.RecyclerView) pager.getChildAt(0);
                    var holder = list.findViewHolderForAdapterPosition(index);
                    assertNotNull(holder);
                    String[] copy = activity.getResources().getStringArray(pages[index]);
                    assertEquals(7, copy.length);
                    TextView title = holder.itemView.findViewById(R.id.guide_title);
                    assertEquals(copy[0], title.getText().toString());
                    TextView next = activity.findViewById(R.id.guide_next);
                    assertEquals(context.getString(index == pages.length - 1 ? R.string.close
                            : R.string.guide_next), next.getText().toString());
                    assertTrue(next.isEnabled());
                });
            }
            scenario.onActivity(activity -> activity.findViewById(R.id.guide_next).performClick());
        }
        assertTrue(UserGuidePreferences.shouldShowOnStartup(context, launcher, false));
    }

    @Test public void aboutReplaysEvenAfterSkipWithoutReenablingStartup() {
        UserGuidePreferences.skip(context);
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(
                UserGuideActivity.class.getName(), null, false);
        int[] settingsColors = new int[2];
        try (ActivityScenario<SettingsActivity> scenario = ActivityScenario.launch(SettingsActivity.class)) {
            scenario.onActivity(activity -> {
                var toolbar = activity.findViewById(R.id.settings_toolbar);
                settingsColors[0] = MaterialColors.getColor(toolbar, R.attr.colorPrimary);
                settingsColors[1] = MaterialColors.getColor(toolbar, android.R.attr.colorBackground);
                String aboutKey = activity.getString(R.string.pref_about_key);
                SettingsFragment settings = currentScreen(activity);
                PreferenceScreen about = settings.findPreference(aboutKey);
                assertNotNull(about);
                assertTrue(activity.onPreferenceStartScreen(settings, about));
                activity.getSupportFragmentManager().executePendingTransactions();
                SettingsFragment screen = currentScreen(activity);
                assertEquals(aboutKey, screen.getPreferenceScreen().getKey());
                Preference guide = screen.findPreference("pref_user_guide");
                assertNotNull(guide);
                assertTrue(screen.onPreferenceTreeClick(guide));
            });
            Activity replay = monitor.waitForActivityWithTimeout(5000);
            assertNotNull(replay);
            try {
                assertTrue(replay.getIntent().getBooleanExtra(UserGuideActivity.EXTRA_REPLAY, false));
                instrumentation.runOnMainSync(() -> {
                    MaterialButton next = replay.findViewById(R.id.guide_next);
                    assertEquals(settingsColors[0], next.getBackgroundTintList().getDefaultColor());
                    assertEquals(settingsColors[1], ((android.graphics.drawable.ColorDrawable)
                            replay.findViewById(R.id.guide_root).getBackground()).getColor());
                    TextView close = replay.findViewById(R.id.guide_skip);
                    assertTrue(close.isEnabled());
                    assertEquals(context.getString(R.string.close), close.getText().toString());
                    close.performClick();
                });
            } finally {
                instrumentation.runOnMainSync(replay::finish);
            }
            assertFalse(UserGuidePreferences.shouldShowOnStartup(context, launcher, false));
        } finally {
            instrumentation.removeMonitor(monitor);
        }
    }

    private static SettingsFragment currentScreen(SettingsActivity activity) {
        return (SettingsFragment) activity.getSupportFragmentManager().findFragmentById(R.id.settings_container);
    }
}
