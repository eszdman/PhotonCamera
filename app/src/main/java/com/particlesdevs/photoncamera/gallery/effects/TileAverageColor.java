package com.particlesdevs.photoncamera.gallery.effects;

/** Alpha-weighted RGB mean of a small, uniformly sampled thumbnail. No image blur. */
public final class TileAverageColor {
    private TileAverageColor() { }

    public static int fromArgb(int[] pixels, int count) {
        if (count < 0 || count > pixels.length) throw new IllegalArgumentException("Invalid pixel count");
        long red = 0, green = 0, blue = 0, weight = 0;
        for (int i = 0; i < count; i++) {
            int pixel = pixels[i];
            int alpha = pixel >>> 24;
            weight += alpha;
            red += ((pixel >>> 16) & 255) * alpha;
            green += ((pixel >>> 8) & 255) * alpha;
            blue += (pixel & 255) * alpha;
        }
        if (weight == 0) return 0xff000000;
        return 0xff000000 | ((int) (red / weight) << 16)
                | ((int) (green / weight) << 8) | (int) (blue / weight);
    }
}
