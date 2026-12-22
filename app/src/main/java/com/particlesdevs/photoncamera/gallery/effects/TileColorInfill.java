package com.particlesdevs.photoncamera.gallery.effects;

/** Extends the backdrop's color samples into gaps without moving any photo centers. */
final class TileColorInfill {
    private TileColorInfill() { }

    static int append(float[] xs, float[] ys, int[] colors, int count, int limit,
            int width, float top, int height, float radius) {
        if (count == 0 || count >= limit || width <= 0 || height <= top || radius <= 0f) return count;

        // Space points about two Gaussian radii apart, well inside the four-radius cutoff.
        int columns = Math.max(1, Math.round(width / (2f * radius)));
        int rows = Math.max(1, Math.round((height - top) / (2f * radius)));
        float dx = (float) width / columns;
        float dy = (height - top) / rows;
        float minDistanceSquared = 2.25f * radius * radius;
        int filled = count;
        // Prioritize the empty tail of a short gallery if the sample budget runs out.
        for (int row = rows - 1; row >= 0 && filled < limit; row--) {
            float y = top + (row + 0.5f) * dy;
            for (int col = 0; col < columns && filled < limit; col++) {
                float x = (col + 0.5f) * dx;
                int color = interpolate(xs, ys, colors, count, x, y, minDistanceSquared);
                if (color == 0) continue;
                xs[filled] = x;
                ys[filled] = y;
                colors[filled++] = color;
            }
        }
        return filled;
    }

    // Only real photos contribute. Inverse-square weights favor local colors and
    // gradually blend them together farther away, independent of fill order.
    private static int interpolate(float[] xs, float[] ys, int[] colors, int count,
            float x, float y, float minDistanceSquared) {
        float red = 0f, green = 0f, blue = 0f, total = 0f;
        for (int i = 0; i < count; i++) {
            float dx = x - xs[i], dy = y - ys[i];
            float distanceSquared = dx * dx + dy * dy;
            if (distanceSquared <= minDistanceSquared) return 0; // Already covered by a photo.
            float weight = 1f / distanceSquared;
            int color = colors[i];
            red += ((color >>> 16) & 255) * weight;
            green += ((color >>> 8) & 255) * weight;
            blue += (color & 255) * weight;
            total += weight;
        }
        return 0xff000000 | (Math.round(red / total) << 16)
                | (Math.round(green / total) << 8) | Math.round(blue / total);
    }
}
