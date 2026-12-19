package com.particlesdevs.photoncamera.processing.postpipeline;

import android.hardware.SensorManager;

import com.particlesdevs.photoncamera.control.Gravity;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;

public class CaptureOrientationTest {
    private final Gravity gravity = new Gravity(mock(SensorManager.class));

    @Test public void landscapeTurnsAreOppositeForFrontAndRearSensors() {
        gravity.mGravity = new float[]{9.8f, 0, 0};
        assertEquals(0, gravity.getCameraRotation(90, false));
        assertEquals(0, gravity.getCameraRotation(270, true));
        assertEquals(180, gravity.getCameraRotation(90, true));

        gravity.mGravity = new float[]{-9.8f, 0, 0};
        assertEquals(180, gravity.getCameraRotation(90, false));
        assertEquals(180, gravity.getCameraRotation(270, true));
        assertEquals(0, gravity.getCameraRotation(90, true));
    }

    @Test public void portraitAndMissingGravityKeepSensorRotation() {
        assertEquals(270, gravity.getCameraRotation(270, true));
        gravity.mGravity = new float[]{0, 9.8f, 0};
        assertEquals(270, gravity.getCameraRotation(270, true));
        assertEquals(90, gravity.getCameraRotation(90, false));
        gravity.mGravity = new float[]{0, -9.8f, 0};
        assertEquals(90, gravity.getCameraRotation(270, true));
        assertEquals(270, gravity.getCameraRotation(90, false));
    }

    @Test public void mirrorReflectsOnlyOutputXForEveryRotation() {
        for (int rotation = 0; rotation < 360; rotation += 90) {
            assertEquals(rotation, PostPipeline.renderRotation(rotation, false));
            // Model the shader's source-Y reflection on an asymmetric point.
            double angle = Math.toRadians(rotation);
            double render = Math.toRadians(PostPipeline.renderRotation(rotation, true));
            double x = 2, y = 3;
            double uprightX = x * Math.cos(angle) - y * Math.sin(angle);
            double uprightY = x * Math.sin(angle) + y * Math.cos(angle);
            assertEquals(-uprightX, x * Math.cos(render) + y * Math.sin(render), 1e-6);
            assertEquals(uprightY, x * Math.sin(render) - y * Math.cos(render), 1e-6);
        }
    }
}
