package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.view.ContextThemeWrapper;
import androidx.preference.PreferenceGroup;
import androidx.preference.PreferenceManager;
import androidx.preference.PreferenceScreen;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunableSeekBarPreference;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class KernelDenoisePreferenceTest {
    @Test public void nativeColorScaleIsVisibleInDenoiseSettings() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            Context context = new ContextThemeWrapper(ApplicationProvider.getApplicationContext(),
                    androidx.appcompat.R.style.Theme_AppCompat);
            PreferenceScreen screen = new PreferenceManager(context).createPreferenceScreen(context);
            screen.setKey("pref_tunable_submenu");
            for (Class<?> group : TunableRegistry.TUNABLE_CLASSES)
                TunablePreferenceGenerator.registerTunableClass(group);
            TunablePreferenceGenerator.generatePreferences(context, screen);
            PreferenceGroup denoise = screen.findPreference("pref_category_tunable_denoise");
            assertNotNull(denoise);
            assertTrue(denoise.findPreference("pref_tunable_kerneldenoisev3_colorscale")
                    instanceof TunableSeekBarPreference);
        });
    }
}
