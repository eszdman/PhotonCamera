package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.Gson;
import com.particlesdevs.photoncamera.settings.TunableSettingsAdapter.Setting;
import com.particlesdevs.photoncamera.settings.annotations.Tunable;

import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class DemosaicingPreferenceTest {
    private static final String KEY = "pref_tunable_postpipeline_demosaicingmethod";
    private final Context context = mock(Context.class);
    private final SharedPreferences prefs = mock(SharedPreferences.class);

    @Test
    public void resetUsesNativeChoiceIndexNotLegacyPreferenceValue() {
        Setting method = new Gson().fromJson("{\"type\":\"CHOICE\",\"defaultValue\":0,"
                + "\"entryValues\":[\"tca3fast\",\"tca4pyr\",\"1\",\"0\"]}", Setting.class);
        assertEquals("tca3fast", method.defaultEntryValue());
        method.defaultValue = 1;
        assertEquals("tca4pyr", method.defaultEntryValue());
        method.defaultValue = 3;
        assertEquals("0", method.defaultEntryValue());
    }

    @Tunable(title = "Java choice", entryValues = {"1", "0"}, defaultValue = 0)
    private String javaChoice;

    @Test
    public void javaAnnotationStillMatchesNumericValueBeforeIndex() throws NoSuchFieldException {
        Field field = getClass().getDeclaredField("javaChoice");
        Setting choice = Setting.fromJava(field, field.getAnnotation(Tunable.class));
        assertEquals("0", choice.defaultEntryValue());
    }

    private void migrate(Object method) {
        when(context.getPackageName()).thenReturn("com.particlesdevs.photoncamera.app");
        when(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs);
        when(prefs.contains(KEY)).thenReturn(true);
        doReturn(Collections.singletonMap(KEY, method)).when(prefs).getAll();
        TunableSettingsManager.migrateTunables(context);
    }

    @Test
    public void keepsSavedTca3FastSelection() {
        migrate("tca3fast");
        verify(prefs, never()).edit();
    }

    @Test
    public void keepsSavedTca4PyrSelection() {
        migrate("tca4pyr");
        verify(prefs, never()).edit();
    }

    private void verifyNumericChoice(Number method, String choice) {
        SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        when(prefs.edit()).thenReturn(editor);
        when(editor.putString(KEY, choice)).thenReturn(editor);
        migrate(method);
        verify(editor).putString(KEY, choice);
        verify(editor).apply();
    }

    @Test
    public void preservesLegacyChoice() {
        verifyNumericChoice(0, "0");
    }

    @Test
    public void preservesAmazeChoice() {
        verifyNumericChoice(1.0f, "1");
    }
}
