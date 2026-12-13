package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class MergeKernelWarmupTest {
    @Test
    public void legacyMergeModesKeepTheirSelection() {
        assertEquals("rapid", TunableSettingsManager.canonicalMergeType("tangent"));
        assertEquals("phased", TunableSettingsManager.canonicalMergeType("hybrid"));
        assertEquals("cfaCoverage", TunableSettingsManager.canonicalMergeType("cfaCoverageLanczos"));
    }

    @Test
    public void warmupFollowsCurrentMergeSelection() {
        Context context = mock(Context.class);
        SharedPreferences prefs = mock(SharedPreferences.class);
        when(context.getPackageName()).thenReturn("com.particlesdevs.photoncamera.app");
        when(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs);
        when(prefs.getString("pref_tunable_esd4d_mergetype", "phased"))
                .thenReturn("current", "cfaCoverage", "phased", "rapid", "current");
        assertTrue(TunableSettingsManager.mergeUsesKernelNet(context));
        assertTrue(TunableSettingsManager.mergeUsesKernelNet(context));
        assertFalse(TunableSettingsManager.mergeUsesKernelNet(context));
        assertFalse(TunableSettingsManager.mergeUsesKernelNet(context));
        assertTrue(TunableSettingsManager.mergeUsesKernelNet(context));
    }
}
