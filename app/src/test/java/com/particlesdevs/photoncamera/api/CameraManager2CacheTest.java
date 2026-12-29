package com.particlesdevs.photoncamera.api;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.util.SizeF;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.pro.Specific;
import com.particlesdevs.photoncamera.settings.PreferenceKeys.Key;
import com.particlesdevs.photoncamera.settings.SettingsManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.mockito.Mockito.*;

public class CameraManager2CacheTest {
    private final SettingsManager settings = mock(SettingsManager.class);
    private final CameraManager cameras = mock(CameraManager.class);
    private MockedStatic<PhotonCamera> app;
    private String scope;

    @Before public void setUp() {
        app = mockStatic(PhotonCamera.class);
        app.when(() -> PhotonCamera.getStringStatic(anyInt())).thenAnswer(call -> "key_" + call.getArgument(0));
        Specific specific = new Specific(settings);
        specific.isLoaded = true;
        specific.specificSetting.cameraIDS = new String[]{"1"};
        app.when(PhotonCamera::getSpecific).thenReturn(specific);
        scope = Key.CAMERAS_PREFERENCE_FILE_NAME.mValue;
        when(settings.getStringSet(scope, Key.ALL_CAMERA_IDS_KEY, null)).thenReturn(Set.of("0-7"));
        when(settings.getStringSet(scope, Key.ALL_CAMERA_LENS_KEY, null)).thenReturn(Set.of("{\"id\":\"0-7\",\"face\":0}"));
    }

    @After public void tearDown() {
        app.close();
    }

    @Test public void unversionedCacheIsRebuiltAndVersionWrittenLast() throws Exception {
        CameraCharacteristics chars = mock(CameraCharacteristics.class);
        SizeF size = mock(SizeF.class);
        when(size.getWidth()).thenReturn(5f);
        // The Android JVM stub exposes all CameraCharacteristics keys as null.
        doReturn(CameraCharacteristics.LENS_FACING_FRONT, new float[]{3f}, new float[]{2f}, size, false)
                .when(chars).get(any());
        when(cameras.getCameraCharacteristics("1")).thenReturn(chars);

        assertArrayEquals(new String[]{"1"}, new CameraManager2(cameras, settings).getCameraIdList());
        var writes = inOrder(settings);
        writes.verify(settings).set(scope, Key.ALL_CAMERA_IDS_KEY, Set.of("1"));
        writes.verify(settings).set(eq(scope), eq(Key.ALL_CAMERA_LENS_KEY), anySet());
        writes.verify(settings).set(scope, Key.CAMERA_CACHE_VERSION_KEY, CameraManager2.CAMERA_CACHE_VERSION);
    }

    @Test public void differentVersionRescansAndDoesNotStampFailedDiscovery() throws Exception {
        when(settings.getString(scope, Key.CAMERA_CACHE_VERSION_KEY, null)).thenReturn("old");
        new CameraManager2(cameras, settings);
        verify(cameras).getCameraCharacteristics("1");
        verify(settings, never()).getStringSet(scope, Key.ALL_CAMERA_LENS_KEY, null);
        verify(settings, never()).set(eq(scope), eq(Key.CAMERA_CACHE_VERSION_KEY), anyString());
    }

    @Test public void matchingVersionReusesCacheWithoutCameraQueries() {
        when(settings.getString(scope, Key.CAMERA_CACHE_VERSION_KEY, null)).thenReturn(CameraManager2.CAMERA_CACHE_VERSION);
        assertArrayEquals(new String[]{"0-7"}, new CameraManager2(cameras, settings).getCameraIdList());
        verifyNoInteractions(cameras);
    }

    @Test public void missingLensDataForcesRescanEvenWhenVersionMatches() throws Exception {
        when(settings.getString(scope, Key.CAMERA_CACHE_VERSION_KEY, null)).thenReturn(CameraManager2.CAMERA_CACHE_VERSION);
        when(settings.getStringSet(scope, Key.ALL_CAMERA_LENS_KEY, null)).thenReturn(null);
        new CameraManager2(cameras, settings);
        verify(cameras).getCameraCharacteristics("1");
    }
}
