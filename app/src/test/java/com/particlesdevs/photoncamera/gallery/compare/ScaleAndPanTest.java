package com.particlesdevs.photoncamera.gallery.compare;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class ScaleAndPanTest {
    @Test public void alignmentIsFixedWhenSwitchingTheDrivingPane() {
        ScaleAndPan first = new ScaleAndPan(2f, .4f, .5f);
        ScaleAndPan second = new ScaleAndPan(3f, .5f, .45f);
        ScaleAndPan.Alignment alignment = ScaleAndPan.Alignment.between(first, second);
        check(second, alignment.target(first, true));
        check(first, alignment.target(second, false));

        ScaleAndPan moved = new ScaleAndPan(4f, .6f, .55f);
        ScaleAndPan other = new ScaleAndPan(6f, .7f, .5f);
        check(other, alignment.target(moved, true));
        check(moved, alignment.target(other, false));
    }

    @Test public void lateLoadingPaneInheritsTheCurrentViewport() {
        ScaleAndPan current = new ScaleAndPan(3f, .38f, .55f);
        check(current, ScaleAndPan.Alignment.between(current, null).target(current, true));
        check(current, ScaleAndPan.Alignment.between(null, current).target(current, false));
    }

    private static void check(ScaleAndPan expected, ScaleAndPan actual) {
        assertEquals(expected.zoom(), actual.zoom(), 1e-5f);
        assertEquals(expected.x(), actual.x(), 1e-5f);
        assertEquals(expected.y(), actual.y(), 1e-5f);
    }
}
