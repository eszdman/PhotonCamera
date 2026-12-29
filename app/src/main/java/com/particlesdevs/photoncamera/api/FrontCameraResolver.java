package com.particlesdevs.photoncamera.api;

import android.hardware.camera2.CameraCharacteristics;

import com.particlesdevs.photoncamera.ui.camera.data.CameraLensData;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Repairs automatically scanned selfie routes without changing the rear zoom reference. */
final class FrontCameraResolver {
    private FrontCameraResolver() {}

    static boolean needsResolution(Map<String, CameraLensData> lenses) {
        for (CameraLensData lens : lenses.values()) {
            if (lens.getFacing() == CameraCharacteristics.LENS_FACING_FRONT
                    && !lens.getCameraId().startsWith("0-")) return false;
        }
        return true;
    }

    /** Returns the new selection only if the saved camera was a removed front route. */
    static String replaceFrontRoutes(Map<String, CameraLensData> lenses,
                                     List<CameraLensData> publicFronts, String selected) {
        if (publicFronts.isEmpty()) return null;
        publicFronts.sort(Comparator.comparing(lens -> !"1".equals(lens.getCameraId())));
        CameraLensData main = publicFronts.get(0);
        CameraLensData previous = selected == null ? null : lenses.get(selected);
        lenses.values().removeIf(lens -> lens.getFacing() == CameraCharacteristics.LENS_FACING_FRONT);
        for (CameraLensData front : publicFronts) {
            front.setZoomFactor(front.getCamera35mmFocalLength() / main.getCamera35mmFocalLength());
            lenses.put(front.getCameraId(), front);
        }
        return previous != null && previous.getFacing() == CameraCharacteristics.LENS_FACING_FRONT
                ? main.getCameraId() : null;
    }
}
