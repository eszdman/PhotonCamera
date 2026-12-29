package com.particlesdevs.photoncamera.api;

import com.particlesdevs.photoncamera.ui.camera.data.CameraLensData;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK;
import static android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT;
import static org.junit.Assert.*;

public class FrontCameraResolverTest {
    private final Map<String, CameraLensData> lenses = new LinkedHashMap<>();

    private static CameraLensData lens(String id, int facing, float focal35) {
        CameraLensData lens = new CameraLensData(id);
        lens.setFacing(facing);
        lens.setCamera35mmFocalLength(focal35);
        return lens;
    }

    private String resolve(String selected, CameraLensData... fronts) {
        return FrontCameraResolver.replaceFrontRoutes(lenses, new ArrayList<>(Arrays.asList(fronts)), selected);
    }

    @Test
    public void samsungOpensSelfieDirectlyInsteadOfThroughRearZero() {
        lenses.put("0-0", lens("0-0", LENS_FACING_BACK, 26));
        lenses.put("0-1", lens("0-1", LENS_FACING_FRONT, 27));
        assertTrue(FrontCameraResolver.needsResolution(lenses));
        assertEquals("1", resolve("0-1", lens("1", LENS_FACING_FRONT, 27)));
        assertArrayEquals(new String[]{"0-0", "1"}, lenses.keySet().toArray());
        assertFalse(FrontCameraResolver.needsResolution(lenses));
    }

    @Test
    public void pixelUsesPublicLogicalFrontInsteadOfHiddenMemberAndKeepsRearZoom() {
        lenses.put("0-2", lens("0-2", LENS_FACING_BACK, 25));
        lenses.put("0-4", lens("0-4", LENS_FACING_BACK, 115));
        lenses.get("0-4").setZoomFactor(4.525f);
        lenses.put("0-7", lens("0-7", LENS_FACING_FRONT, 21));
        assertEquals("1", resolve("0-7", lens("1", LENS_FACING_FRONT, 22)));
        assertFalse(lenses.containsKey("0-7"));
        assertEquals(22f, lenses.get("1").getCamera35mmFocalLength(), 0f);
        assertEquals(4.525f, lenses.get("0-4").getZoomFactor(), 0f);
    }

    @Test
    public void prefersOneRegardlessOfOrderWithoutChangingSelectedRear() {
        lenses.put("0-2", lens("0-2", LENS_FACING_BACK, 25));
        assertNull(resolve("0-2", lens("6", LENS_FACING_FRONT, 12), lens("1", LENS_FACING_FRONT, 24)));
        assertArrayEquals(new String[]{"0-2", "1", "6"}, lenses.keySet().toArray());
        assertEquals(1f, lenses.get("1").getZoomFactor(), 0f);
        assertEquals(0.5f, lenses.get("6").getZoomFactor(), 0f);
    }

    @Test
    public void fallsBackToAnotherPublicFrontWhenOneIsRear() {
        lenses.put("0-1", lens("0-1", LENS_FACING_BACK, 25));
        assertNull(resolve(null, lens("5", LENS_FACING_FRONT, 24)));
        assertArrayEquals(new String[]{"0-1", "5"}, lenses.keySet().toArray());
        assertEquals(1f, lenses.get("5").getZoomFactor(), 0f);
    }

    @Test
    public void noPublicFrontLeavesScanAndSelectionAlone() {
        lenses.put("0-7", lens("0-7", LENS_FACING_FRONT, 21));
        assertNull(resolve("0-7"));
        assertTrue(lenses.containsKey("0-7"));
    }
}
