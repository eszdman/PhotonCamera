package com.particlesdevs.photoncamera.gallery.effects;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RenderNode;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import java.util.ArrayList;

/** Views of one cached background. Copies translate/clip the source, never warp it. */
final class LowResolutionColorView extends View {
    /**
     * Stored resolution divisor: the field is rasterized into a 1/SCALE layer
     * and upsampled by its compositing layer, which samples with linear
     * ({@link Paint#FILTER_BITMAP_FLAG}) filtering. The field is a smooth
     * Gaussian, so an eighth-resolution layer is indistinguishable from a
     * quarter-resolution one at a quarter of the GPU storage and fill cost.
     */
    static final int SCALE = 8;
    private final Source source;
    private float sampleX, sampleY;

    LowResolutionColorView(Context context, TileColorFieldDrawable field) {
        this(context, new Source(field));
    }

    LowResolutionColorView(Context context, LowResolutionColorView original) {
        this(context, original.source);
    }

    private LowResolutionColorView(Context context, Source source) {
        super(context);
        this.source = source;
        source.listeners.add(this::invalidate);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setClickable(false);
    }

    void setFullSize(int width, int height) { source.resize(width, height); }

    void setSampleOrigin(float x, float y) {
        if (sampleX == x && sampleY == y) return;
        sampleX = x;
        sampleY = y;
        invalidate();
    }

    void addCopyListener(Runnable listener) { source.listeners.add(listener); }

    void drawCopy(Canvas canvas, float x, float y) {
        int saved = canvas.save();
        canvas.translate(-x, -y);
        source.draw(canvas);
        canvas.restoreToCount(saved);
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        // HWUI may release the compositing layer while stopped. The tile colors and
        // dimensions can be identical on return, so don't wait for a grid change.
        if (visibility == VISIBLE && source != null) source.invalidateDrawable(source.field);
    }

    @Override protected void onDraw(@NonNull Canvas canvas) {
        int saved = canvas.save();
        canvas.clipRect(0, 0, getWidth(), getHeight());
        drawCopy(canvas, sampleX, sampleY);
        canvas.restoreToCount(saved);
    }

    private static final class Source implements Drawable.Callback {
        final TileColorFieldDrawable field;
        final ArrayList<Runnable> listeners = new ArrayList<>();
        final CachedLayer layer = Build.VERSION.SDK_INT >= 29 ? new CachedLayer() : null;
        int width = 1, height = 1;
        boolean dirty = true;

        Source(TileColorFieldDrawable field) {
            this.field = field;
            field.setCallback(this);
        }

        void resize(int width, int height) {
            width = Math.max(1, width);
            height = Math.max(1, height);
            if (this.width == width && this.height == height) return;
            this.width = width;
            this.height = height;
            invalidateDrawable(field);
        }

        void draw(Canvas canvas) {
            if (layer != null && canvas.isHardwareAccelerated()) {
                if (dirty || !layer.node.hasDisplayList()) {
                    layer.record(field, width, height);
                    dirty = false;
                }
                int saved = canvas.save();
                canvas.scale(SCALE, SCALE);
                layer.draw(canvas);
                canvas.restoreToCount(saved);
            } else {
                field.setBounds(0, 0, width, height);
                field.draw(canvas);
            }
        }

        @Override public void invalidateDrawable(@NonNull Drawable who) {
            dirty = true;
            for (Runnable listener : listeners) listener.run();
        }
        @Override public void scheduleDrawable(@NonNull Drawable who, @NonNull Runnable what, long when) { }
        @Override public void unscheduleDrawable(@NonNull Drawable who, @NonNull Runnable what) { }
    }

    @RequiresApi(29)
    private static final class CachedLayer {
        private final RenderNode node = new RenderNode("Gallery Gaussian source");
        CachedLayer() {
            node.setUseCompositingLayer(true, new Paint(Paint.FILTER_BITMAP_FLAG));
        }
        void record(TileColorFieldDrawable field, int width, int height) {
            int w = (width + SCALE - 1) / SCALE;
            int h = (height + SCALE - 1) / SCALE;
            node.setPosition(0, 0, w, h);
            Canvas recording = node.beginRecording(w, h);
            recording.scale(1f / SCALE, 1f / SCALE);
            field.setBounds(0, 0, width, height);
            field.draw(recording);
            node.endRecording();
        }
        void draw(Canvas canvas) { canvas.drawRenderNode(node); }
    }
}
