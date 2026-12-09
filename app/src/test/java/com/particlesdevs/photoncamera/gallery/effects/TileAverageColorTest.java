package com.particlesdevs.photoncamera.gallery.effects;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class TileAverageColorTest {
    @Test public void averagesChannelsInsteadOfPickingCenterPixel() {
        assertEquals(0xff555555, TileAverageColor.fromArgb(
                new int[]{0xffff0000, 0xff00ff00, 0xff0000ff}, 3));
    }
    @Test public void preservesUniformColorAndBlack() {
        assertEquals(0xff123456, TileAverageColor.fromArgb(new int[]{0xff123456, 0xff123456}, 2));
        assertEquals(0xff000000, TileAverageColor.fromArgb(new int[]{0xff000000}, 1));
    }
    @Test public void transparentPixelsDoNotBiasColor() {
        assertEquals(0xffff0000, TileAverageColor.fromArgb(new int[]{0xffff0000, 0x000000ff}, 2));
        assertEquals(0xff000000, TileAverageColor.fromArgb(new int[]{0x00ffffff}, 1));
    }
    @Test public void respectsSampleCountAndEmptyInput() {
        assertEquals(0xff123456, TileAverageColor.fromArgb(new int[]{0xff123456, 0xffffffff}, 1));
        assertEquals(0xff000000, TileAverageColor.fromArgb(new int[0], 0));
    }
}
