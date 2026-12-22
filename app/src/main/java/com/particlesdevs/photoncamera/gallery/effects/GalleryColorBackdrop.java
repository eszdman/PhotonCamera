package com.particlesdevs.photoncamera.gallery.effects;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.AppBarLayout;
import com.particlesdevs.photoncamera.R;

import java.util.WeakHashMap;

/** Opt-in comparison surface. It never changes, blurs, or re-decodes the photo tiles. */
public final class GalleryColorBackdrop implements AutoCloseable, ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
    private final View root;
    private final RecyclerView grid;
    private final LowResolutionColorView backgroundView;
    private final LowResolutionColorView headerView;
    private final Capsule navigationSurface;
    private final Capsule selectionSurface;
    private final Capsule queueSurface;
    private final android.widget.TextView visibleMonth;
    private final TileColorFieldDrawable background = new TileColorFieldDrawable();
    private final WeakHashMap<Bitmap, CachedColor> colors = new WeakHashMap<>();
    private final float[] xs = new float[TileColorFieldDrawable.MAX_SAMPLES];
    private final float[] ys = new float[TileColorFieldDrawable.MAX_SAMPLES];
    private final int[] rgb = new int[TileColorFieldDrawable.MAX_SAMPLES];
    private final int[] samples = new int[64];
    private final int[] rootLocation = new int[2];
    private final int[] location = new int[2];
    private ViewTreeObserver observedTree;
    private long lastFingerprint = Long.MIN_VALUE;

    public GalleryColorBackdrop(View root, RecyclerView grid) {
        this.root = root;
        this.grid = grid;
        visibleMonth = new android.widget.TextView(root.getContext());
        float density = root.getResources().getDisplayMetrics().density;
        visibleMonth.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(48 * density)));
        visibleMonth.setPadding(Math.round(24 * density), 0, Math.round(24 * density), Math.round(12 * density));
        visibleMonth.setGravity(android.view.Gravity.CENTER_VERTICAL);
        visibleMonth.setTextSize(16);
        visibleMonth.setTextColor(Color.rgb(184, 184, 184));
        visibleMonth.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        android.widget.TextView title = root.findViewById(R.id.gallery_title);
        ViewGroup titleRow = (ViewGroup) title.getParent();
        titleRow.addView(visibleMonth);
        titleRow.removeView(title);
        android.widget.LinearLayout toolbar = root.findViewById(R.id.gallery_toolbar);
        title.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        title.setTextSize(24);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        title.setPaddingRelative(Math.round(12 * density), 0, Math.round(8 * density), 0);
        toolbar.addView(title, 0);
        root.setBackgroundColor(Color.BLACK);
        backgroundView = new LowResolutionColorView(root.getContext(), background);
        androidx.constraintlayout.widget.ConstraintLayout.LayoutParams backdropParams =
                new androidx.constraintlayout.widget.ConstraintLayout.LayoutParams(1, 1);
        backdropParams.leftToLeft = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID;
        backdropParams.topToTop = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID;
        ((ViewGroup) root).setClipToPadding(false);
        ((ViewGroup) root).addView(backgroundView, 0, backdropParams);
        headerView = new LowResolutionColorView(root.getContext(), backgroundView);
        androidx.constraintlayout.widget.ConstraintLayout.LayoutParams headerParams =
                new androidx.constraintlayout.widget.ConstraintLayout.LayoutParams(1, 1);
        headerParams.leftToLeft = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID;
        headerParams.topToTop = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID;
        ((ViewGroup) root).addView(headerView, 1, headerParams);
        android.util.Log.i("GalleryColorBackdrop", background.usesRuntimeShader()
                ? "Average-RGB field: Gaussian sparse points, eighth-resolution GPU layer" : "Average-RGB field: gradient fallback");
        // The Photos rectangle should reveal the same color field as the gutters.
        clearAppBarBackground(root);
        navigationSurface = new Capsule(backgroundView, root.findViewById(R.id.gallery_navigation), 0f);
        selectionSurface = new Capsule(backgroundView, root.findViewById(R.id.gallery_selection_bar), 28f * density);
        queueSurface = new Capsule(backgroundView, root.findViewById(R.id.library_raw_queue), 28f * density);
        root.addOnAttachStateChangeListener(this);
        if (root.isAttachedToWindow()) onViewAttachedToWindow(root);
    }

    @Override public void onViewAttachedToWindow(View view) {
        lastFingerprint = Long.MIN_VALUE;
        observedTree = view.getViewTreeObserver();
        observedTree.addOnPreDrawListener(this);
    }

    @Override public void onViewDetachedFromWindow(View view) {
        stopObservingTree();
    }

    private void stopObservingTree() {
        if (observedTree != null && observedTree.isAlive()) observedTree.removeOnPreDrawListener(this);
        observedTree = null;
    }

    private void clearAppBarBackground(View view) {
        if (view instanceof AppBarLayout) {
            AppBarLayout titlePanel = (AppBarLayout) view;
            titlePanel.setBackgroundColor(Color.TRANSPARENT);
            titlePanel.setStatusBarForeground(null);
            titlePanel.setStateListAnimator(null);
            titlePanel.setElevation(0f);
            titlePanel.setLiftOnScroll(false);
            androidx.core.view.ViewCompat.setBackgroundTintList(titlePanel, null);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) clearAppBarBackground(group.getChildAt(i));
        }
    }

    @Override public boolean onPreDraw() {
        if (grid.getAdapter() instanceof com.particlesdevs.photoncamera.gallery.adapters.ImageGridAdapter
                && grid.getLayoutManager() instanceof androidx.recyclerview.widget.LinearLayoutManager) {
            com.particlesdevs.photoncamera.gallery.adapters.ImageGridAdapter adapter =
                    (com.particlesdevs.photoncamera.gallery.adapters.ImageGridAdapter) grid.getAdapter();
            int first = ((androidx.recyclerview.widget.LinearLayoutManager) grid.getLayoutManager())
                    .findFirstVisibleItemPosition();
            String month = adapter.getMonthLabel(first);
            if (!android.text.TextUtils.equals(visibleMonth.getText(), month)) visibleMonth.setText(month);
            int visibility = adapter.getItemCount() == 0 ? View.GONE : View.VISIBLE;
            if (visibleMonth.getVisibility() != visibility) visibleMonth.setVisibility(visibility);
        }
        int layerWidth = root.getWidth();
        int layerHeight = root.getHeight();
        ViewGroup.LayoutParams layerParams = backgroundView.getLayoutParams();
        if (layerParams.width != layerWidth || layerParams.height != layerHeight) {
            layerParams.width = layerWidth;
            layerParams.height = layerHeight;
            backgroundView.setLayoutParams(layerParams);
        }
        backgroundView.setTranslationX(-root.getPaddingLeft());
        backgroundView.setTranslationY(-root.getPaddingTop());
        backgroundView.setFullSize(root.getWidth(), root.getHeight());
        root.getLocationInWindow(rootLocation);
        int count = 0;
        float tileWidth = 0;
        long fingerprint = root.getWidth() * 31L + root.getHeight();
        for (int i = 0; i < grid.getChildCount() && count < xs.length; i++) {
            ImageView tile = grid.getChildAt(i).findViewById(R.id.square_image_view);
            if (tile == null || tile.getWidth() == 0 || !(tile.getDrawable() instanceof BitmapDrawable)) continue;
            Bitmap bitmap = ((BitmapDrawable) tile.getDrawable()).getBitmap();
            if (bitmap == null || bitmap.isRecycled() || bitmap.getConfig() == Bitmap.Config.HARDWARE) continue;
            tile.getLocationInWindow(location);
            float y = location[1] - rootLocation[1] + tile.getHeight() / 2f;
            if (y < -tile.getHeight() || y > root.getHeight() + tile.getHeight()) continue;
            int color = average(bitmap);
            // Keep exact tile geometry: quantization exposes crop seams at the title edge.
            xs[count] = location[0] - rootLocation[0] + tile.getWidth() / 2f;
            ys[count] = y;
            rgb[count] = color;
            fingerprint = (fingerprint * 31 + color) * 31 + (int) xs[count];
            fingerprint = fingerprint * 31 + (int) ys[count];
            tileWidth = Math.max(tileWidth, tile.getWidth());
            count++;
        }
        grid.getLocationInWindow(location);
        float contentTop = Math.max(0, location[1] - rootLocation[1]);
        fingerprint = fingerprint * 31 + (int) contentTop;
        fingerprint = (fingerprint * 31 + count) * 31 + (int) tileWidth;
        // Moving a copy does not change the field it samples.
        float stripTop = Math.min(contentTop + tileWidth / 2f,
                Math.max(0f, root.getHeight() - contentTop));
        navigationSurface.updateSampling(rootLocation);
        selectionSurface.updateSampling(rootLocation);
        queueSurface.updateSampling(rootLocation);
        if (fingerprint != lastFingerprint) {
            lastFingerprint = fingerprint;
            // Keep each tile's point local: a large radius averages whole rows into gray.
            float radius = Math.max(tileWidth * 0.65f, 1f);
            // Don't let synthetic samples displace real photos in the gradient fallback.
            int limit = background.usesRuntimeShader() ? xs.length : TileColorFieldDrawable.MAX_FALLBACK_SAMPLES;
            int filled = TileColorInfill.append(xs, ys, rgb, count, limit,
                    layerWidth, contentTop, layerHeight, radius);
            background.setSamples(xs, ys, rgb, filled, radius);
            ViewGroup.LayoutParams headerParams = headerView.getLayoutParams();
            if (headerParams.width != root.getWidth() || headerParams.height != (int) contentTop) {
                headerParams.width = root.getWidth();
                headerParams.height = (int) contentTop;
                headerView.setLayoutParams(headerParams);
            }
            headerView.setTranslationX(-root.getPaddingLeft());
            headerView.setTranslationY(-root.getPaddingTop());
            headerView.setSampleOrigin(0f, stripTop);
        }
        return true;
    }

    private int average(Bitmap bitmap) {
        int generation = bitmap.getGenerationId();
        CachedColor cached = colors.get(bitmap);
        if (cached != null && cached.generation == generation) return cached.color;
        // Only 64 uniformly spaced RGB samples once per loaded thumbnail. No GPU
        // readback, full-image processing, per-frame pixel reads, or bitmap blur.
        for (int y = 0; y < 8; y++) {
            int py = Math.min(bitmap.getHeight() - 1, (2 * y + 1) * bitmap.getHeight() / 16);
            for (int x = 0; x < 8; x++) {
                int px = Math.min(bitmap.getWidth() - 1, (2 * x + 1) * bitmap.getWidth() / 16);
                samples[y * 8 + x] = bitmap.getPixel(px, py);
            }
        }
        int color = TileAverageColor.fromArgb(samples, samples.length);
        colors.put(bitmap, new CachedColor(generation, color));
        return color;
    }

    @Override public void close() {
        root.removeOnAttachStateChangeListener(this);
        stopObservingTree();
        colors.clear();
    }

    private static final class CachedColor {
        final int generation;
        final int color;
        CachedColor(int generation, int color) { this.generation = generation; this.color = color; }
    }

    /** Opaque color-only glass prevents the sharp photos below showing through the pill. */
    private static final class Capsule extends Drawable {
        private final LowResolutionColorView source;
        private final View owner;
        private final float radius;
        private static final int GLASS_TINT = 0x20000000;
        private final int[] parentLocation = new int[2];
        private float sampleX, sampleY, scaleX = 1f, scaleY = 1f;
        private final Paint surfacePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final RectF rect = new RectF();
        Capsule(LowResolutionColorView source, View owner, float radius) {
            this.source = source;
            this.owner = owner;
            this.radius = radius;
            source.addCopyListener(this::invalidateSelf);
            owner.setBackground(this);
        }
        void updateSampling(int[] rootLocation) {
            if (owner.getVisibility() != View.VISIBLE) return;
            float sx = owner.getScaleX(), sy = owner.getScaleY();
            // Account for the floating surface’s parent offset in root space,
            // retaining the owner's subpixel transform during bar animations.
            View parent = (View) owner.getParent();
            parent.getLocationInWindow(parentLocation);
            float x = parentLocation[0] - rootLocation[0] - parent.getScrollX() + owner.getX() + owner.getPivotX() * (1f - sx);
            float y = parentLocation[1] - rootLocation[1] - parent.getScrollY() + owner.getY() + owner.getPivotY() * (1f - sy);
            if (sampleX == x && sampleY == y && scaleX == sx && scaleY == sy) return;
            sampleX = x;
            sampleY = y;
            scaleX = sx;
            scaleY = sy;
            invalidateSelf();
        }
        private float cornerRadius() { return radius > 0f ? radius : rect.height() / 2f; }
        @Override protected void onBoundsChange(@NonNull Rect bounds) {
            rect.set(bounds);
            clip.rewind();
            clip.addRoundRect(rect, cornerRadius(), cornerRadius(), Path.Direction.CW);
        }
        @Override public void getOutline(@NonNull Outline outline) {
            outline.setRoundRect(getBounds(), cornerRadius());
        }
        @Override public void draw(@NonNull Canvas canvas) {
            if (scaleX == 0f || scaleY == 0f) return;
            int save = surfacePaint.getAlpha() == 255 && surfacePaint.getColorFilter() == null
                    ? canvas.save() : canvas.saveLayer(rect, surfacePaint);
            canvas.clipPath(clip);
            // Keep the photo field in root space while the clipped bar morphs.
            canvas.scale(1f / scaleX, 1f / scaleY);
            source.drawCopy(canvas, sampleX, sampleY);
            canvas.drawColor(GLASS_TINT);
            canvas.restoreToCount(save);
        }
        @Override public void setAlpha(int alpha) { surfacePaint.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(@Nullable ColorFilter filter) { surfacePaint.setColorFilter(filter); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
