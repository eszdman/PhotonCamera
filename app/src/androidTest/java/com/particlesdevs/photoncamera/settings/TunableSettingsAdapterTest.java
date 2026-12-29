package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.preference.PreferenceManager;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class TunableSettingsAdapterTest {
    @Test public void existingNativeKeysRoundTripThroughBackupAndMerge() {
        Context app = ApplicationProvider.getApplicationContext();
        String file = "native-tunable-roundtrip";
        Context context = new ContextWrapper(app) {
            @Override public SharedPreferences getSharedPreferences(String ignored, int mode) {
                return app.getSharedPreferences(file, mode);
            }
        };
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        try {
            prefs.edit().clear().putInt("pref_tunable_esd4d_gyroonly", 1)
                    .putInt("pref_tunable_esd4d_motionnoisecleanup", 0)
                    .putString("pref_tunable_esd4d_alignerselect", "off")
                    .putFloat("pref_tunable_kerneldenoisev3_wienerstrength", 0.75f)
                    .putString("pref_tunable_initial_postlut", "custom.png")
                    .putString("unrelated", "keep").commit();
            double[] custom = TunableSettingsAdapter.mergePacket(prefs.getAll());
            Map<String, Object> backup = TunableSettingsManager.exportTunableSettings(context);
            assertEquals(1f, backup.get("ESD4D.gyroOnly"));
            assertEquals(0f, backup.get("ESD4D.motionNoiseCleanup"));
            assertEquals("off", backup.get("ESD4D.alignerSelect"));
            assertEquals(0.75f, backup.get("KernelDenoiseV3.wienerStrength"));
            assertEquals("custom.png", backup.get("Initial.postlut"));

            TunableSettingsManager.resetAllToDefaults(context);
            assertEquals("keep", prefs.getString("unrelated", null));
            assertTrue(TunableSettingsManager.exportTunableSettings(context).isEmpty());
            double[] defaults = TunableSettingsAdapter.mergePacket(prefs.getAll());
            assertEquals(defaults[0], custom[0], 0);
            int changed = 0;
            for (int i = 1; i < custom.length; i++) if (defaults[i] != custom[i]) changed++;
            assertEquals(3, changed);

            TunableSettingsManager.importTunableSettings(context, backup);
            assertEquals(1, prefs.getInt("pref_tunable_esd4d_gyroonly", 0));
            assertEquals(0, prefs.getInt("pref_tunable_esd4d_motionnoisecleanup", 1));
            assertEquals(0.75f, prefs.getFloat("pref_tunable_kerneldenoisev3_wienerstrength", 0), 0);
            assertEquals(backup, TunableSettingsManager.exportTunableSettings(context));
            assertArrayEquals(custom, TunableSettingsAdapter.mergePacket(prefs.getAll()), 0);
        } finally {
            app.deleteSharedPreferences(file);
        }
    }
}
