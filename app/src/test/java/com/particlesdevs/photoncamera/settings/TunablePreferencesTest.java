package com.particlesdevs.photoncamera.settings;

import android.content.Context;

import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunablePngPreference;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class TunablePreferencesTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void resolvesOnlyTheSelectedPrivatePngFromTheSnapshot() throws Exception {
        Context context = mock(Context.class);
        when(context.getFilesDir()).thenReturn(folder.getRoot());
        folder.newFolder("tunable_pngs");
        File file = folder.newFile("tunable_pngs/Sunset 🌅.png");
        folder.newFile("outside.png");
        String key = "pref_tunable_initial_postlut";
        String[] pairs = {"pref_tunable_other", "ignored", key, file.getName()};
        assertArrayEquals(file.getAbsolutePath().getBytes(StandardCharsets.UTF_8),
                TunablePngPreference.postLutPath(context, pairs));
        for (String bad : new String[]{"", "missing.png", "../outside.png", "Sunset\0.png"}) {
            pairs[3] = bad;
            assertNull(TunablePngPreference.postLutPath(context, pairs));
        }
    }

    @Test public void serializesOnlyTunableEntriesWithoutCoercingStoredChoices() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("pref_tunable_postpipeline_tonepipeline", "new");
        values.put("pref_sensorconfig_0_whiteleveloverride", 1023);
        values.put("pref_tunable_autoexposurecurve_enablewp", true);
        values.put("pref_tunable_autoexposurecurve_histsize", 512);
        values.put("pref_tunable_initial_tonemix", .25f);
        values.put("pref_tunable_future_field", " 007 ");
        values.put("other_pref_tunable_test", 0);
        String[] pairs = TunablePreferences.snapshot(values);
        values.clear();
        assertArrayEquals(new String[]{"pref_tunable_postpipeline_tonepipeline", "new",
                "pref_tunable_autoexposurecurve_enablewp", "true",
                "pref_tunable_autoexposurecurve_histsize", "512",
                "pref_tunable_initial_tonemix", "0.25", "pref_tunable_future_field", " 007 "}, pairs);
    }

    @Test public void noOverridesIsAnEmptySnapshot() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("pref_tunable", "no separator");
        values.put(null, 1);
        assertArrayEquals(new String[0], TunablePreferences.snapshot(values));
    }
}
