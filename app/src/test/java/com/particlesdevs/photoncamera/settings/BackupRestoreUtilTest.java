package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.settings.BackupRestoreUtil.Section;
import com.particlesdevs.photoncamera.util.SimpleStorageHelper;

import org.junit.Test;
import org.mockito.MockedStatic;

import java.io.ByteArrayOutputStream;
import java.util.EnumSet;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class BackupRestoreUtilTest {
    @Test public void sectionsAreIndependent() throws Exception {
        Context context = mock(Context.class);
        SharedPreferences main = mock(SharedPreferences.class);
        SharedPreferences lenses = mock(SharedPreferences.class);
        when(context.getPackageName()).thenReturn("test");
        when(context.getString(R.string.settings_backup_saved, "DCIM/PhotonCamera/backup.json"))
                .thenReturn("Сохранено: DCIM/PhotonCamera/backup.json");
        when(context.getString(R.string._per_lens)).thenReturn("_lenses");
        when(context.getSharedPreferences("test_preferences", 0)).thenReturn(main);
        when(context.getSharedPreferences("test_lenses", 0)).thenReturn(lenses);
        doReturn(Map.of("normal", 1, "pref_tunable_gain", 2)).when(main).getAll();
        doReturn(Map.of("settings_for_camera_0", "{\"zoom\":3}")).when(lenses).getAll();
        try (MockedStatic<SimpleStorageHelper> storage = mockStatic(SimpleStorageHelper.class);
             MockedStatic<TunableSettingsManager> tuning = mockStatic(TunableSettingsManager.class)) {
            storage.when(() -> SimpleStorageHelper.hasStorageAccess(context)).thenReturn(true);
            tuning.when(() -> TunableSettingsManager.exportTunableSettings(context)).thenReturn(Map.of("gain", 2));
            for (int mask = 1; mask < 8; mask++) {
                EnumSet<Section> selected = EnumSet.noneOf(Section.class);
                if ((mask & 1) != 0) selected.add(Section.SETTINGS);
                if ((mask & 2) != 0) selected.add(Section.TUNABLE);
                if ((mask & 4) != 0) selected.add(Section.PER_LENS);
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                storage.when(() -> SimpleStorageHelper.openOutputStream(context, "backup.json")).thenReturn(output);
                String result = BackupRestoreUtil.backupSettings(context, "backup", selected);
                assertEquals("Сохранено: DCIM/PhotonCamera/backup.json", result);
                JsonObject json = JsonParser.parseString(output.toString()).getAsJsonObject();
                assertEquals(selected.contains(Section.SETTINGS), json.has("main_preferences"));
                assertEquals(selected.contains(Section.TUNABLE), json.has("tunable_settings"));
                assertEquals(selected.contains(Section.PER_LENS), json.has("per_lens_settings"));
                assertFalse(json.has("adaptive_noise_model"));
                if (selected.contains(Section.TUNABLE)) {
                    assertEquals("tunable_settings", json.keySet().toArray()[json.size() - 1]);
                }
                if (json.has("main_preferences")) {
                    assertFalse(json.getAsJsonObject("main_preferences").has("pref_tunable_gain"));
                    assertEquals(1, json.getAsJsonObject("main_preferences").get("normal").getAsInt());
                }
            }
        }
    }
}
