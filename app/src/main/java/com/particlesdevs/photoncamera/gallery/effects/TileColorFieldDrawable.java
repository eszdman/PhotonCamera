package com.particlesdevs.photoncamera.gallery.effects;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

/** A static sparse-point field: one externally averaged RGB at each visible tile center. */
public final class TileColorFieldDrawable extends Drawable {
    public static final int MAX_SAMPLES = 64;
    private static final int MAX_FALLBACK_SAMPLES = 32;
    private static final int SAMPLES_DIRTY = 1;
    private static final int ORIGIN_DIRTY = 2;
    private static final int STRENGTH_DIRTY = 4;
    private static final float DEFAULT_RADIUS = 200f;

    private final float[] centers = new float[MAX_SAMPLES * 2];
    private final float[] rgb = new float[MAX_SAMPLES * 3];
    private final int[] sourceColors = new int[MAX_SAMPLES];
    private final float[] sampleBounds = new float[4];
    private final RadialGradient[] gradients = new RadialGradient[MAX_FALLBACK_SAMPLES];
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint compositePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF layerBounds = new RectF();
    private final Api33Renderer renderer;
    private int count;
    private int gradientCount;
    private int alpha = 255;
    private int dirty = SAMPLES_DIRTY | ORIGIN_DIRTY | STRENGTH_DIRTY;
    private float radius = DEFAULT_RADIUS;
    private float originX;
    private float originY;
    private float strength = 1f;
    private boolean gradientsDirty = true;
    private ColorFilter colorFilter;

    public TileColorFieldDrawable() {
        Api33Renderer candidate = null;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                candidate = new Api33Renderer();
            } catch (RuntimeException unsupportedShader) {
                // Preserve the bounded legacy renderer on incompatible drivers.
            }
        }
        renderer = candidate;
    }

    /** Diagnostic for the opt-in comparison build; no per-frame logging. */
    public boolean usesRuntimeShader() { return renderer != null; }

    /** Copies at most MAX_SAMPLES root-local pixel centers and RGB colors; retains no input arrays. */
    public void setSamples(@Nullable float[] x, @Nullable float[] y,
            @Nullable int[] colors, int count, float radius) {
        int limit = x == null || y == null || colors == null ? 0
                : Math.min(MAX_SAMPLES, Math.min(Math.max(0, count),
                        Math.min(colors.length, Math.min(x.length, y.length))));
        float newRadius = Float.isFinite(radius) && radius > 0f ? Math.max(1f, radius) : DEFAULT_RADIUS;
        boolean changed = this.radius != newRadius;
        int accepted = 0;
        for (int i = 0; i < limit; i++) {
            if (!Float.isFinite(x[i]) || !Float.isFinite(y[i])) continue;
            int color = colors[i] & 0x00ffffff;
            int xy = accepted * 2;
            if (centers[xy] != x[i] || centers[xy + 1] != y[i]
                    || sourceColors[accepted] != color) changed = true;
            centers[xy] = x[i];
            centers[xy + 1] = y[i];
            sourceColors[accepted] = color;
            accepted++;
        }
        if (this.count != accepted) changed = true;
        if (!changed) return;
        this.count = accepted;
        this.radius = newRadius;
        updateColorsAndBounds();
        gradientsDirty = true;
        dirty |= SAMPLES_DIRTY;
        invalidateSelf();
    }

    /**
     * This surface's bounds-local (0,0) in root-field pixels. Root uses (0,0),
     * capsule uses its root-relative top-left. Both receive identical samples/radius.
     */
    public void setOrigin(float x, float y) {
        float newX = Float.isFinite(x) ? x : 0f;
        float newY = Float.isFinite(y) ? y : 0f;
        if (originX == newX && originY == newY) return;
        originX = newX;
        originY = newY;
        dirty |= ORIGIN_DIRTY;
        invalidateSelf();
    }

    /** Brightness multiplier, 0..1 (default 1); opacity is controlled separately. */
    public void setStrength(float strength) {
        float value = Float.isFinite(strength) ? clamp(strength) : 1f;
        if (this.strength == value) return;
        this.strength = value;
        gradientsDirty = true;
        dirty |= STRENGTH_DIRTY;
        invalidateSelf();
    }

    private void updateColorsAndBounds() {
        sampleBounds[0] = sampleBounds[2] = count == 0 ? 0f : centers[0];
        sampleBounds[1] = sampleBounds[3] = count == 0 ? 0f : centers[1];
        for (int i = 0; i < count; i++) {
            sampleBounds[0] = Math.min(sampleBounds[0], centers[i * 2]);
            sampleBounds[1] = Math.min(sampleBounds[1], centers[i * 2 + 1]);
            sampleBounds[2] = Math.max(sampleBounds[2], centers[i * 2]);
            sampleBounds[3] = Math.max(sampleBounds[3], centers[i * 2 + 1]);
            int color = sourceColors[i];
            float red = Color.red(color) / 255f;
            float green = Color.green(color) / 255f;
            float blue = Color.blue(color) / 255f;
            float luma = red * 0.2126f + green * 0.7152f + blue * 0.0722f;
            rgb[i * 3] = tint(red, luma);
            rgb[i * 3 + 1] = tint(green, luma);
            rgb[i * 3 + 2] = tint(blue, luma);
        }
    }

    private static float tint(float channel, float luma) {
        return clamp((luma + (channel - luma) * 1.12f) * 0.85f + 0.03f);
    }

    private static float clamp(float value) { return Math.max(0f, Math.min(1f, value)); }

    @Override protected void onBoundsChange(@NonNull Rect bounds) { dirty |= ORIGIN_DIRTY; }

    @Override public void draw(@NonNull Canvas canvas) {
        Rect bounds = getBounds();
        if (bounds.isEmpty() || alpha == 0) return;
        if (renderer != null && Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated()) {
            renderer.update(this, bounds, dirty);
            dirty = 0;
            paint.setShader(renderer.shader);
            paint.setAlpha(alpha);
            paint.setColorFilter(colorFilter);
            canvas.drawRect(bounds, paint);
        } else {
            drawGradients(canvas, bounds);
        }
    }

    private void drawGradients(Canvas canvas, Rect bounds) {
        if (gradientsDirty) rebuildGradients();
        int saved = canvas.save();
        canvas.clipRect(bounds);
        if (alpha != 255 || colorFilter != null) {
            layerBounds.set(bounds);
            compositePaint.setAlpha(alpha);
            compositePaint.setColorFilter(colorFilter);
            canvas.saveLayer(layerBounds, compositePaint);
        }
        paint.setShader(null);
        paint.setColorFilter(null);
        paint.setColor(opaqueColor(0.03f, 0.03f, 0.035f));
        canvas.drawRect(bounds, paint);
        canvas.translate(bounds.left - originX, bounds.top - originY);
        drawGradientRegion(canvas, originX, originY, originX + bounds.width(),
                originY + bounds.height(), 0f, 0f);
        paint.setShader(null);
        canvas.restoreToCount(saved);
    }

    private void drawGradientRegion(Canvas canvas, float left, float top, float right,
            float bottom, float shiftX, float shiftY) {
        if (right <= left || bottom <= top) return;
        int saved = canvas.save();
        canvas.clipRect(left, top, right, bottom);
        canvas.translate(shiftX, shiftY);
        float support = radius * 2f;
        for (int i = 0; i < gradientCount; i++) {
            int sample = i * count / gradientCount;
            float cx = centers[sample * 2];
            float cy = centers[sample * 2 + 1];
            paint.setShader(gradients[i]);
            canvas.drawRect(cx - support, cy - support, cx + support, cy + support, paint);
        }
        canvas.restoreToCount(saved);
    }

    private void rebuildGradients() {
        gradientCount = Math.min(count, MAX_FALLBACK_SAMPLES);
        for (int i = 0; i < gradientCount; i++) {
            int sample = i * count / gradientCount;
            int index = sample * 3;
            int color = opaqueColor(rgb[index], rgb[index + 1], rgb[index + 2]) & 0x00ffffff;
            gradients[i] = new RadialGradient(centers[sample * 2], centers[sample * 2 + 1],
                    radius * 2f, new int[]{0xff000000 | color, 0x60000000 | color, color},
                    new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
        }
        for (int i = gradientCount; i < gradients.length; i++) gradients[i] = null;
        gradientsDirty = false;
    }

    private int opaqueColor(float red, float green, float blue) {
        return Color.rgb(Math.round(clamp(red * strength) * 255f),
                Math.round(clamp(green * strength) * 255f),
                Math.round(clamp(blue * strength) * 255f));
    }

    @Override public void setAlpha(int alpha) {
        int value = Math.max(0, Math.min(255, alpha));
        if (this.alpha == value) return;
        this.alpha = value;
        invalidateSelf();
    }

    @Override public int getAlpha() { return alpha; }

    @Override public void setColorFilter(@Nullable ColorFilter colorFilter) {
        if (this.colorFilter == colorFilter) return;
        this.colorFilter = colorFilter;
        invalidateSelf();
    }

    @Nullable @Override public ColorFilter getColorFilter() { return colorFilter; }

    @Override public int getOpacity() {
        return alpha == 0 ? PixelFormat.TRANSPARENT
                : alpha == 255 && colorFilter == null ? PixelFormat.OPAQUE : PixelFormat.TRANSLUCENT;
    }

    @RequiresApi(33)
    private static final class Api33Renderer {
        // Direct sparse-point shader: no bitmap, texture input, blur pass or global mean.
        private static final String SOURCE =
                "uniform float2 centers[64];\n"
                + "uniform float3 colors[64];\n"
                + "uniform int count;\n"
                + "uniform float inverseRadius;\n"
                + "uniform float2 origin;\n"
                + "uniform float strength;\n"
                + "half4 main(float2 position) {\n"
                + "  if (count == 0) return half4(half3(0.03, 0.03, 0.035) * strength, 1.0);\n"
                // Immutable background coordinates; UI layers copy this source.
                + "  float2 p = position + origin;\n"
                + "  float3 sum = float3(0.0);\n"
                + "  float total = 0.0;\n"
                + "  for (int i = 0; i < 64; ++i) {\n"
                + "    if (i >= count) break;\n"
                + "    float2 delta = (p - centers[i]) * inverseRadius;\n"
                // Cheap bounding-box rejection before distance/exp for distant points.
                + "    if (abs(delta.x) >= 4.0 || abs(delta.y) >= 4.0) continue;\n"
                + "    float d2 = dot(delta, delta);\n"
                // Four-sigma truncation is <0.04%; no compact-support edge or boxy plateau.
                + "    float w = exp(-0.5 * d2);\n"
                + "    sum += colors[i] * w;\n"
                + "    total += w;\n"
                + "  }\n"
                + "  if (total > 0.000001) return half4(half3(sum / total * strength), 1.0);\n"
                // Irregular empty regions use a real nearest point, never a global average.
                + "  float nearestDistance = 1.0e30;\n"
                + "  float3 nearestColor = colors[0];\n"
                + "  for (int i = 0; i < 64; ++i) {\n"
                + "    if (i >= count) break;\n"
                + "    float2 delta = p - centers[i];\n"
                + "    float d2 = dot(delta, delta);\n"
                + "    if (d2 < nearestDistance) { nearestDistance = d2; nearestColor = colors[i]; }\n"
                + "  }\n"
                + "  return half4(half3(nearestColor * strength), 1.0);\n"
                + "}\n";
        final RuntimeShader shader = new RuntimeShader(SOURCE);

        void update(TileColorFieldDrawable field, Rect bounds, int dirty) {
            if ((dirty & SAMPLES_DIRTY) != 0) {
                shader.setFloatUniform("centers", field.centers);
                shader.setFloatUniform("colors", field.rgb);
                shader.setIntUniform("count", field.count);
                shader.setFloatUniform("inverseRadius", 1f / field.radius);
            }
            if ((dirty & ORIGIN_DIRTY) != 0) {
                shader.setFloatUniform("origin", field.originX - bounds.left, field.originY - bounds.top);
            }
            if ((dirty & STRENGTH_DIRTY) != 0) shader.setFloatUniform("strength", field.strength);
        }
    }
}
