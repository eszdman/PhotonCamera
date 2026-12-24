package com.particlesdevs.photoncamera.settings;

import android.content.SharedPreferences;

import com.google.gson.Gson;
import com.particlesdevs.photoncamera.app.PhotonCamera;

import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static com.particlesdevs.photoncamera.settings.SettingsManager.SCOPE_GLOBAL;
import static org.mockito.Mockito.*;

public class GalleryFoldersTest {
    private final SettingsManager settings = mock(SettingsManager.class);
    private final SharedPreferences prefs = mock(SharedPreferences.class);
    private String foldersKey;

    @Before public void setUp() {
        // PreferenceKeys resolves resource strings when the enum is initialized.
        try (MockedStatic<PhotonCamera> camera = mockStatic(PhotonCamera.class)) {
            camera.when(() -> PhotonCamera.getStringStatic(anyInt()))
                    .thenAnswer(call -> "key_" + call.getArgument(0));
            foldersKey = PreferenceKeys.Key.FOLDERS_LIST.mValue;
        }
        when(settings.getDefaultPreferences()).thenReturn(prefs);
    }

    @Test public void startupRecoversIdsFromStringifiedLensList() {
        doReturn(Map.of(foldersKey, "[-123, 456, invalid, 456]")).when(prefs).getAll();
        PreferenceKeys.initialise(settings);
        verify(settings).set(SCOPE_GLOBAL, PreferenceKeys.Key.FOLDERS_LIST, Set.of("-123", "456"));
    }

    @Test public void quotedIdsFromBackupsAreRecovered() {
        doReturn(Map.of(foldersKey, "[\"-42\", \"17\"]")).when(prefs).getAll();
        PreferenceKeys.initialise(settings);
        verify(settings).set(SCOPE_GLOBAL, PreferenceKeys.Key.FOLDERS_LIST, Set.of("-42", "17"));
    }

    @Test public void missingSelectionIsNotWritten() {
        doReturn(Map.of()).when(prefs).getAll();
        PreferenceKeys.initialise(settings);
        verify(settings, never()).set(eq(SCOPE_GLOBAL), eq(PreferenceKeys.Key.FOLDERS_LIST), anySet());
    }

    @Test public void unusableSelectionFallsBackToDefaultFolders() {
        doReturn(Map.of(foldersKey, "[]")).when(prefs).getAll();
        PreferenceKeys.initialise(settings);
        verify(settings).set(SCOPE_GLOBAL, PreferenceKeys.Key.FOLDERS_LIST, Set.of());
    }

    private Map<String, Object> galleryPreferences() {
        return new HashMap<>(Map.of(
                foldersKey, Set.of("99"),
                PreferenceKeys.Key.GALLERY_EDGE_TAPS.mValue, "0",
                PreferenceKeys.Key.GALLERY_REPROCESS_OUTPUT.mValue, "image_dng",
                PreferenceKeys.Key.KEY_HIDE_GALLERY_ICON.mValue, "1"));
    }

    @Test public void newLensSnapshotExcludesAllGallerySettings() {
        doReturn(galleryPreferences()).when(prefs).getAll();
        PreferenceKeys.initialise(settings);
        PreferenceKeys.addIds(new String[]{"0"});
        verify(settings).setInitial(PreferenceKeys.Key.PER_LENS_FILE_NAME.mValue, "settings_for_camera_0", "{}");
    }

    @Test public void oldLensSnapshotCannotOverwriteGlobalGallerySettings() {
        doReturn(Map.of(foldersKey, Set.of("42"))).when(prefs).getAll();
        PreferenceKeys.initialise(settings);
        verify(settings, never()).set(eq(SCOPE_GLOBAL), eq(PreferenceKeys.Key.FOLDERS_LIST), anySet());
        Map<String, Object> snapshot = galleryPreferences();
        snapshot.put("other", "1");
        when(settings.getString(PreferenceKeys.Key.PER_LENS_FILE_NAME.mValue, "settings_for_camera_0", null))
                .thenReturn(new Gson().toJson(snapshot));
        PreferenceKeys.loadSettingsForCamera("0");
        verify(settings).set(SCOPE_GLOBAL, "other", "1");
        for (String key : galleryPreferences().keySet()) {
            verify(settings, never()).set(eq(SCOPE_GLOBAL), eq(key), anyString());
        }
    }
}
