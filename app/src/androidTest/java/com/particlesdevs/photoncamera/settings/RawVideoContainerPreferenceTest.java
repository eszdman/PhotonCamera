package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.app.PhotonCamera;

import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

@RunWith(AndroidJUnit4.class)
public class RawVideoContainerPreferenceTest {
    @Test public void retiredSelectionMigratesAndSupportedSelectionsStayUnchanged() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            SettingsManager settings = PhotonCamera.getSettingsManagerStatic();
            SharedPreferences preferences = settings.getDefaultPreferences();
            String key = PreferenceKeys.Key.KEY_RAWVIDEO_CONTAINER.mValue;
            String original = preferences.getString(key, null);
            try {
                preferences.edit().remove(key).apply();
                assertEquals("craw_live", PreferenceKeys.getRawVideoContainer());
                for (String retired : new String[]{"mcraw", "craw_fast"}) {
                    preferences.edit().putString(key, retired).apply();
                    assertEquals("craw_live", PreferenceKeys.getRawVideoContainer());
                    PreferenceKeys.initialise(settings);
                    assertEquals("craw_live", preferences.getString(key, null));
                }
                for (String supported : new String[]{"dng", "zip", "craw_live", "craw_dense"}) {
                    preferences.edit().putString(key, supported).apply();
                    PreferenceKeys.initialise(settings);
                    assertEquals(supported, preferences.getString(key, null));
                    assertEquals(supported, PreferenceKeys.getRawVideoContainer());
                }
            } finally {
                preferences.edit().putString(key, original).apply();
            }
        });
    }

    @Test public void rawVideoSelectorListsOnlySupportedContainers() {
        Context context = ApplicationProvider.getApplicationContext();
        String[] entries = context.getResources().getStringArray(R.array.rawvideo_container_entryvalues);
        assertArrayEquals(new String[]{"dng", "zip", "craw_live", "craw_dense"}, entries);
        assertEquals(entries.length, context.getResources().getStringArray(R.array.rawvideo_container_entries).length);
        assertEquals("craw_live", context.getString(R.string.pref_rawvideo_container_default));
    }
}
