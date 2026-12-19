package com.particlesdevs.photoncamera.settings;

import android.content.SharedPreferences;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Size;

import com.particlesdevs.photoncamera.api.CameraReflectionApi;
import com.particlesdevs.photoncamera.util.RawFormat;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static android.graphics.ImageFormat.RAW10;
import static android.graphics.ImageFormat.RAW12;
import static android.graphics.ImageFormat.RAW_SENSOR;
import static com.particlesdevs.photoncamera.util.RawFormat.RAW14;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class RawStreamConfigTest {
    private final SharedPreferences prefs = mock(SharedPreferences.class);
    private final StreamConfigurationMap map = mock(StreamConfigurationMap.class);
    private final Size target = mock(Size.class);
    private final VendorStreamConfigurations vendor = mock(VendorStreamConfigurations.class);

    @Test
    public void listsOnlyDetectedPackedOutputsAcrossBothMaps() {
        assertArrayEquals(new String[]{"RAW_PACKED(AUTO)", "RAW_SENSOR", "RAW10", "RAW14"},
                RawStreamConfig.choices(new int[]{ImageFormat.JPEG, RAW_SENSOR, RAW10, ImageFormat.RAW_PRIVATE},
                        new int[]{RAW14, RAW10}));
        assertArrayEquals(new String[]{"RAW_PACKED(AUTO)", "RAW_SENSOR"}, RawStreamConfig.choices(null, null));
    }

    @Test
    public void defaultMatchesWhiteLevelPrecisely() {
        when(prefs.getString("pref_sensorconfig_2_rawformat", "RAW_PACKED(AUTO)")).thenReturn("RAW_PACKED(AUTO)");
        when(map.getOutputFormats()).thenReturn(new int[]{RAW_SENSOR, RAW10, RAW12, RAW14});
        for (int format : new int[]{RAW10, RAW12, RAW14}) {
            when(map.getOutputSizes(format)).thenReturn(new Size[]{target});
        }
        assertEquals(RAW10, select(1023));
        assertEquals(RAW12, select(4000));
        assertEquals(RAW12, select(4095));
        assertEquals(RAW14, select(16383));
        assertEquals(RAW_SENSOR, select(65535));
        assertEquals(RAW_SENSOR, select(null));
        assertEquals(RAW_SENSOR, select(0));
        when(map.getOutputFormats()).thenReturn(new int[]{RAW10, RAW14});
        assertEquals(RAW_SENSOR, select(4095));
    }

    @Test
    public void perSensorOverridesRespectTargetSizeIncludingHighResolution() {
        when(prefs.getString("pref_sensorconfig_2_rawformat", RawStreamConfig.AUTO)).thenReturn("RAW10");
        when(prefs.getString("pref_sensorconfig_3_rawformat", RawStreamConfig.AUTO)).thenReturn("RAW_SENSOR");
        when(map.getOutputFormats()).thenReturn(new int[]{RAW10, RAW12});
        when(map.getOutputSizes(RAW10)).thenReturn(new Size[]{mock(Size.class)});
        when(map.getOutputSizes(RAW12)).thenReturn(new Size[]{target});
        assertEquals(RAW_SENSOR, select(4095));
        when(map.getHighResolutionOutputSizes(RAW10)).thenReturn(new Size[]{target});
        assertEquals(RAW10, select(4095));
        assertEquals(RAW_SENSOR, RawStreamConfig.select(prefs, "3", map, vendor, target, 4095));
        when(map.getOutputFormats()).thenReturn(new int[]{RAW12});
        assertEquals(RAW_SENSOR, select(4095));
    }

    @Test
    public void lowerPrecisionStreamsUseUnshiftedLevelsOnlyOnce() {
        float[] black = {256, 257, 258, 259};
        assertEquals(4095, RawFormat.adjustLevels(RAW_SENSOR, 4095, black));
        assertEquals(4095, RawFormat.adjustLevels(RAW12, 4095, black));
        assertEquals(1023, RawFormat.adjustLevels(RAW10, 4095, black));
        assertEquals(1023, RawFormat.adjustLevels(RAW10, 1023, black));
        assertArrayEquals(new float[]{64, 64.25f, 64.5f, 64.75f}, black, 0f);
    }

    @Test
    public void vendorOnlyFormatAndVendorOnlySizeRequireExplicitSelection() {
        when(map.getOutputFormats()).thenReturn(new int[]{RAW_SENSOR, RAW10});
        when(map.getOutputSizes(RAW10)).thenReturn(new Size[]{mock(Size.class)});
        when(vendor.supports(RAW12, target)).thenReturn(true);
        when(vendor.supports(RAW10, target)).thenReturn(true);
        when(prefs.getString(RawStreamConfig.key("2"), RawStreamConfig.AUTO))
                .thenReturn(RawStreamConfig.AUTO, RawStreamConfig.AUTO, "RAW_SENSOR", "RAW12", "RAW10", "RAW14");
        assertEquals(RAW_SENSOR, select(4095));
        assertEquals(RAW_SENSOR, select(1023));
        assertEquals(RAW_SENSOR, select(4095));
        verifyNoInteractions(vendor);
        assertEquals(RAW12, select(1023));
        assertEquals(RAW10, select(4095));
        assertEquals(RAW_SENSOR, select(16383));
    }

    @Test
    public void mergesOnlyValidVendorOutputTuplesAtTheirExactSize() {
        CameraCharacteristics sensor = mock(CameraCharacteristics.class);
        var raw = tag("xiaomi.scaler.availableRawStreamConfigurations");
        var extra = tag("vendor.availableSuperResolutionStreamConfigurations");
        var invalid = tag("vendor.malformedStreamConfigurations");
        var broken = tag("vendor.brokenStreamConfigurations");
        when(sensor.get(broken)).thenThrow(new IllegalArgumentException());
        when(sensor.get(invalid)).thenReturn(new int[]{RAW14, 4096, 3072, 0, 1});
        when(sensor.get(raw)).thenReturn(new int[]{RAW10, 4096, 3072, 0, RAW14, 4096, 3072, 1,
                RAW14, 0, 3072, 0, RAW14, 4095, 3072, 0, RAW14, 4096, 3071, 0});
        when(sensor.get(extra)).thenReturn(new int[]{RAW12, 8192, 6144, 0, RAW10, 4096, 3072, 0});
        try (var reflection = mockStatic(CameraReflectionApi.class)) {
            reflection.when(() -> CameraReflectionApi.getCameraCharacteristicsKeys(sensor, null, false))
                    .thenReturn(new ArrayList<>(Arrays.asList(broken, invalid, raw, extra)));
            VendorStreamConfigurations outputs = new VendorStreamConfigurations(sensor);
            assertArrayEquals(new String[]{RawStreamConfig.AUTO, "RAW_SENSOR", "RAW10", "RAW12"},
                    RawStreamConfig.choices(new int[]{RAW10}, null, outputs.formats()));
            when(target.getWidth()).thenReturn(4096);
            when(target.getHeight()).thenReturn(3072);
            when(map.getOutputFormats()).thenReturn(new int[]{RAW_SENSOR});
            when(prefs.getString(RawStreamConfig.key("2"), RawStreamConfig.AUTO)).thenReturn("RAW10", "RAW12");
            assertEquals(RAW10, RawStreamConfig.select(prefs, "2", map, outputs, target, 4095));
            assertEquals(RAW_SENSOR, RawStreamConfig.select(prefs, "2", map, outputs, target, 4095));
            when(target.getWidth()).thenReturn(8192);
            when(target.getHeight()).thenReturn(6144);
            assertEquals(RAW12, RawStreamConfig.select(prefs, "2", map, outputs, target, 4095));
        }
    }

    @Test
    public void fallsBackToPublicVendorKeysIfReflectionIsUnavailable() {
        CameraCharacteristics sensor = mock(CameraCharacteristics.class);
        var raw = tag("vendor.availableStreamConfigurations");
        when(sensor.getKeys()).thenReturn(Arrays.asList(raw));
        when(sensor.get(raw)).thenReturn(new int[]{RAW14, 4096, 3072, 0});
        try (var reflection = mockStatic(CameraReflectionApi.class)) {
            reflection.when(() -> CameraReflectionApi.getCameraCharacteristicsKeys(sensor, null, false))
                    .thenReturn(null);
            assertArrayEquals(new int[]{RAW14}, new VendorStreamConfigurations(sensor).formats());
            when(sensor.getKeys()).thenThrow(new AssertionError("availableCharacteristicsKeys must be non-null"));
            assertArrayEquals(new int[0], new VendorStreamConfigurations(sensor).formats());
        }
    }

    @SuppressWarnings("unchecked")
    private static CameraCharacteristics.Key<int[]> tag(String name) {
        CameraCharacteristics.Key<int[]> key = mock(CameraCharacteristics.Key.class);
        when(key.getName()).thenReturn(name);
        return key;
    }

    private int select(Integer white) {
        return RawStreamConfig.select(prefs, "2", map, vendor, target, white);
    }
}
