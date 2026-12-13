package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.os.Looper;
import android.view.ContextThemeWrapper;

import androidx.preference.Preference;
import androidx.preference.PreferenceManager;
import androidx.preference.PreferenceScreen;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.particlesdevs.photoncamera.settings.annotations.TunableAction;
import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunableActionPreference;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class TunableActionTest {
    public static class Actions {
        static volatile int calls;
        static volatile boolean ranOnMain;
        static CountDownLatch finished;

        @TunableAction(title = "Test action", category = "Test actions")
        public static void run() {
            ranOnMain = Looper.myLooper() == Looper.getMainLooper();
            calls++;
            finished.countDown();
        }

        @TunableAction(title = "Invalid action", category = "Test actions")
        public void invalidInstanceMethod() {}
    }

    @Test public void adaptiveNoiseResetIsRegisteredAsAConfirmedMergeAction() throws Exception {
        assertTrue(Arrays.asList(TunableRegistry.TUNABLE_CLASSES).contains(DynamicNoiseStore.class));
        Method reset = DynamicNoiseStore.class.getDeclaredMethod("resetAdaptiveNoiseModel");
        assertTrue(Modifier.isStatic(reset.getModifiers()));
        assertTrue(Modifier.isPublic(reset.getModifiers()));
        assertEquals(void.class, reset.getReturnType());
        TunableAction action = reset.getAnnotation(TunableAction.class);
        assertNotNull(action);
        assertEquals("Merge", action.category());
        assertFalse(action.confirmation().isEmpty());
    }

    @Test public void hotPixelResetIsConfirmedAndReportsNativeCountWithoutResetting() throws Exception {
        assertTrue(Arrays.asList(TunableRegistry.TUNABLE_CLASSES).contains(HotPixelStore.class));
        Method reset = HotPixelStore.class.getMethod("resetAdaptiveHotPixelMap");
        assertTrue(Modifier.isStatic(reset.getModifiers()));
        assertEquals(void.class, reset.getReturnType());
        TunableAction action = reset.getAnnotation(TunableAction.class);
        assertNotNull(action);
        assertEquals("Merge", action.category());
        assertFalse(action.confirmation().isEmpty());
        Method summary = HotPixelStore.class.getMethod(action.summaryMethod());
        assertEquals(String.class, summary.getReturnType());
        assertTrue(((String) summary.invoke(null)).matches(".*: [0-9]+"));
    }

    public static class CountAction {
        static int saved;

        @TunableAction(title = "Reset", summaryMethod = "summary")
        public static void reset() { saved = 0; }

        public static String summary() {
            assertNotSame(Looper.getMainLooper(), Looper.myLooper());
            return "Saved: " + saved;
        }
    }

    @Test public void summaryLoadsOffMainAndRefreshesAfterAction() throws Exception {
        CountAction.saved = 42;
        Method reset = CountAction.class.getMethod("reset");
        CountDownLatch loaded = new CountDownLatch(1), refreshed = new CountDownLatch(1);
        Preference[] button = new Preference[1];
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            Context context = new ContextThemeWrapper(ApplicationProvider.getApplicationContext(),
                    androidx.appcompat.R.style.Theme_AppCompat);
            button[0] = new TunableActionPreference(context, reset, reset.getAnnotation(TunableAction.class)) {
                @Override public void setSummary(CharSequence summary) {
                    assertSame(Looper.getMainLooper(), Looper.myLooper());
                    super.setSummary(summary);
                    if ("Saved: 42".equals(summary)) loaded.countDown();
                    if ("Saved: 0".equals(summary)) refreshed.countDown();
                }
            };
            button[0].onAttached();
        });
        assertTrue(loaded.await(5, TimeUnit.SECONDS));
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() ->
                button[0].getOnPreferenceClickListener().onPreferenceClick(button[0]));
        assertTrue(refreshed.await(5, TimeUnit.SECONDS));
    }

    @Test public void generatedActionIsExplicitNonPersistentAndRunsOffMainThread() throws Exception {
        Actions.calls = 0;
        Actions.ranOnMain = true;
        Actions.finished = new CountDownLatch(1);
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            Context context = new ContextThemeWrapper(ApplicationProvider.getApplicationContext(),
                    androidx.appcompat.R.style.Theme_AppCompat);
            PreferenceScreen screen = new PreferenceManager(context).createPreferenceScreen(context);
            screen.setKey("pref_tunable_submenu");
            TunablePreferenceGenerator.registerTunableClass(Actions.class);
            TunablePreferenceGenerator.generatePreferences(context, screen);
            Preference button = screen.findPreference("pref_tunable_action_actions_run");
            assertTrue(button instanceof TunableActionPreference);
            assertFalse(button.isPersistent());
            assertEquals("Test action", button.getTitle());
            assertNotNull(screen.findPreference("pref_category_tunable_test_actions"));
            assertNull(screen.findPreference("pref_tunable_action_actions_invalidinstancemethod"));
            assertEquals(0, Actions.calls);
            // Generating again must not duplicate or execute an action.
            int categories = screen.getPreferenceCount();
            TunablePreferenceGenerator.generatePreferences(context, screen);
            assertEquals(categories, screen.getPreferenceCount());
            assertSame(button, screen.findPreference("pref_tunable_action_actions_run"));
            assertEquals(0, Actions.calls);
            assertTrue(button.getOnPreferenceClickListener().onPreferenceClick(button));
        });
        assertTrue(Actions.finished.await(5, TimeUnit.SECONDS));
        assertEquals(1, Actions.calls);
        assertFalse(Actions.ranOnMain);
    }
}
