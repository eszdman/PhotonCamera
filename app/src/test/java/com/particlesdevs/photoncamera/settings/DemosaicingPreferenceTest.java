package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Test;

import java.util.Collections;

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
