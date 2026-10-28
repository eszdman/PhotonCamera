package com.particlesdevs.photoncamera.processing.render;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;

public class ConverterDisplayP3Test {

    @Test
    public void srgbToDisplayP3PreservesNeutral() {
        float[] out = new float[3];
        Converter.map(Converter.sRGBtoDisplayP3, new float[]{1f, 1f, 1f}, out);
        assertArrayEquals(new float[]{1f, 1f, 1f}, out, 1e-6f);
    }

    @Test
    public void srgbToDisplayP3MapsPrimaries() {
        float[] out = new float[3];
        Converter.map(Converter.sRGBtoDisplayP3, new float[]{1f, 0f, 0f}, out);
        assertArrayEquals(new float[]{0.8224621f, 0.0331942f, 0.0170826f}, out, 1e-6f);
    }

    @Test
    public void displayP3LumaCoefficientsSumToOne() {
        assertEquals(1f, Converter.sDisplayP3Luma[0] + Converter.sDisplayP3Luma[1]
                + Converter.sDisplayP3Luma[2], 1e-6f);
    }

    @Test
    public void toDisplayP3ComposesWithoutChangingInput() {
        float[] input = {2f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0.5f};
        float[] original = input.clone();
        float[] out = Converter.toDisplayP3(input);
        assertNotNull(out);
        assertNotSame(input, out);
        assertArrayEquals(original, input, 0f);
        assertArrayEquals(new float[]{
                0.8224621f * 2f, 0.1775379f, 0f,
                0.0331942f * 2f, 0.9668058f, 0f,
                0.0170826f * 2f, 0.0723974f, 0.9105200f * 0.5f
        }, out, 1e-6f);
    }

    @Test
    public void toDisplayP3HandlesNull() {
        assertNull(Converter.toDisplayP3((float[]) null));
        assertNull(Converter.toDisplayP3((float[][]) null));
    }
}
