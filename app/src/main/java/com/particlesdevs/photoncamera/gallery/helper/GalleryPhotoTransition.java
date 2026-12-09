package com.particlesdevs.photoncamera.gallery.helper;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.interpolator.view.animation.FastOutSlowInInterpolator;
import androidx.recyclerview.widget.RecyclerView;
import androidx.transition.Transition;
import androidx.transition.TransitionListenerAdapter;
import androidx.transition.TransitionValues;
import androidx.viewpager2.widget.ViewPager2;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.views.CustomSSIV;

/** Morphs a single frozen image, never two differently cropped live view hierarchies. */
public final class GalleryPhotoTransition extends Transition {
    private static final String BOUNDS = "gallery:photo:bounds";
    private static final String PHOTO = "gallery:photo:isPhoto";
    private static final String SNAPSHOT = "gallery:photo:snapshot";
    private static final String ROOT = "gallery:photo:root";
    private static final int MAX_SNAPSHOT_SIDE = 1600;

    public GalleryPhotoTransition() {
        setDuration(300);
        setInterpolator(new FastOutSlowInInterpolator());
    }

    @Override public String[] getTransitionProperties() { return new String[]{BOUNDS, PHOTO}; }
    @Override public void captureStartValues(@NonNull TransitionValues values) { capture(values); }
    @Override public void captureEndValues(@NonNull TransitionValues values) { capture(values); }

    private void capture(TransitionValues values) {
        View view = values.view;
        boolean photo = view instanceof ViewPager2;
        if (!photo && view.getId() != R.id.image_card) return;
        if (view.getWidth() <= 0 || view.getHeight() <= 0) return;
        values.values.put(PHOTO, photo);
        if (!photo) {
            values.values.put(BOUNDS, screenBounds(view));
            return;
        }
        ViewPager2 pager = (ViewPager2) view;
        CustomSSIV image = currentImage(pager);
        Snapshot snapshot = image == null ? null : snapshot(image);
        if (snapshot == null) return;
        values.values.put(BOUNDS, snapshot.visibleBounds);
        values.values.put(SNAPSHOT, snapshot);
        // The photo fragment's root also contains its black surface and controls.
        // Hide all of them, otherwise the root covers the grid behind the overlay.
        values.values.put(ROOT, view.getParent() instanceof View ? (View) view.getParent() : view);
        addListener(new TransitionListenerAdapter() {
            @Override public void onTransitionEnd(@NonNull Transition transition) { release(transition); }
            @Override public void onTransitionCancel(@NonNull Transition transition) { release(transition); }
            private void release(Transition transition) {
                if (!snapshot.claimed) snapshot.recycle();
                transition.removeListener(this);
            }
        });
    }

    @Nullable @Override public Animator createAnimator(@NonNull ViewGroup sceneRoot,
            @Nullable TransitionValues startValues, @Nullable TransitionValues endValues) {
        if (startValues == null || endValues == null) return null;
        boolean startPhoto = Boolean.TRUE.equals(startValues.values.get(PHOTO));
        boolean endPhoto = Boolean.TRUE.equals(endValues.values.get(PHOTO));
        if (startPhoto == endPhoto) return null;
        TransitionValues photoValues = startPhoto ? startValues : endValues;
        TransitionValues tileValues = startPhoto ? endValues : startValues;
        Snapshot image = (Snapshot) photoValues.values.get(SNAPSHOT);
        RectF tileScreen = (RectF) tileValues.values.get(BOUNDS);
        View photoRoot = (View) photoValues.values.get(ROOT);
        if (image == null || image.bitmap.isRecycled() || tileScreen == null || tileScreen.isEmpty()
                || photoRoot == null || image.visibleBounds.isEmpty()) return null;

        int[] location = new int[2];
        sceneRoot.getLocationOnScreen(location);
        RectF tile = local(tileScreen, location);
        RectF photo = local(image.visibleBounds, location);
        RectF fullPhoto = local(image.imageBounds, location);
        RectF fullTile = centerCrop(image.bitmap.getWidth(), image.bitmap.getHeight(), tile);
        PhotoDrawable drawable = new PhotoDrawable(image.bitmap, tile, photo, fullTile, fullPhoto);
        drawable.setBounds(0, 0, sceneRoot.getWidth(), sceneRoot.getHeight());
        View tileView = tileValues.view;
        float photoAlpha = photoRoot.getAlpha();
        float tileAlpha = tileView.getAlpha();
        image.claimed = true;
        boolean opening = endPhoto;
        ValueAnimator animator = ValueAnimator.ofFloat(opening ? 0f : 1f, opening ? 1f : 0f);

        final class Cleanup extends TransitionListenerAdapter {
            boolean finished;
            boolean installed;
            void install() {
                if (finished || installed) return;
                installed = true;
                drawable.progress = opening ? 0f : 1f;
                photoRoot.setAlpha(0f);
                tileView.setAlpha(0f);
                sceneRoot.getOverlay().add(drawable);
            }
            void finish() {
                if (finished) return;
                finished = true;
                if (installed) {
                    sceneRoot.getOverlay().remove(drawable);
                    photoRoot.setAlpha(photoAlpha);
                    tileView.setAlpha(tileAlpha);
                }
                image.recycle();
                GalleryPhotoTransition.this.removeListener(this);
            }
            @Override public void onTransitionEnd(@NonNull Transition transition) { finish(); }
            @Override public void onTransitionCancel(@NonNull Transition transition) { finish(); }
        }
        Cleanup cleanup = new Cleanup();
        addListener(cleanup);
        animator.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationStart(Animator animation) { cleanup.install(); }
            @Override public void onAnimationEnd(Animator animation) { cleanup.finish(); }
            @Override public void onAnimationCancel(Animator animation) { cleanup.finish(); }
        });
        animator.addUpdateListener(value -> {
            if (!cleanup.finished) {
                drawable.progress = (float) value.getAnimatedValue();
                drawable.invalidateSelf();
            }
        });
        return animator;
    }

    private static RectF screenBounds(View view) {
        int[] location = new int[2];
        view.getLocationOnScreen(location);
        return new RectF(location[0], location[1], location[0] + view.getWidth(), location[1] + view.getHeight());
    }

    private static RectF local(RectF screen, int[] origin) {
        RectF result = new RectF(screen);
        result.offset(-origin[0], -origin[1]);
        return result;
    }

    private static RectF centerCrop(int width, int height, RectF clip) {
        float scale = Math.max(clip.width() / width, clip.height() / height);
        float w = width * scale;
        float h = height * scale;
        return new RectF(clip.centerX() - w / 2, clip.centerY() - h / 2,
                clip.centerX() + w / 2, clip.centerY() + h / 2);
    }

    @Nullable private static CustomSSIV currentImage(ViewPager2 pager) {
        if (pager.getChildCount() == 0 || !(pager.getChildAt(0) instanceof RecyclerView)) return null;
        RecyclerView recycler = (RecyclerView) pager.getChildAt(0);
        RecyclerView.ViewHolder holder = recycler.findViewHolderForAdapterPosition(pager.getCurrentItem());
        return holder == null ? null : findImage(holder.itemView);
    }

    @Nullable private static CustomSSIV findImage(View view) {
        if (view instanceof CustomSSIV) return (CustomSSIV) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                CustomSSIV image = findImage(group.getChildAt(i));
                if (image != null) return image;
            }
        }
        return null;
    }

    @Nullable private static Snapshot snapshot(CustomSSIV view) {
        if (view.getWidth() <= 0 || view.getHeight() <= 0) return null;
        Bitmap preview = view.getLoadingPreview();
        RectF full = null;
        if (view.isReady()) {
            int orientation = view.getAppliedOrientation();
            boolean swap = orientation == 90 || orientation == 270;
            int width = swap ? view.getSHeight() : view.getSWidth();
            int height = swap ? view.getSWidth() : view.getSHeight();
            PointF first = view.sourceToViewCoord(0, 0);
            PointF last = view.sourceToViewCoord(width, height);
            if (first != null && last != null) full = new RectF(first.x, first.y, last.x, last.y);
        } else if (preview != null && !preview.isRecycled()) {
            float scale = Math.min((float) view.getWidth() / preview.getWidth(),
                    (float) view.getHeight() / preview.getHeight());
            float w = preview.getWidth() * scale;
            float h = preview.getHeight() * scale;
            full = new RectF((view.getWidth() - w) / 2, (view.getHeight() - h) / 2,
                    (view.getWidth() + w) / 2, (view.getHeight() + h) / 2);
        }
        if (full == null || full.isEmpty() || !finite(full)) return null;
        RectF visible = new RectF(full);
        if (!visible.intersect(0, 0, view.getWidth(), view.getHeight())) return null;
        // RAW preview and the orientation-corrected RAW image can disagree. Never
        // stretch a differently oriented preview into the actual photo geometry.
        if (preview != null && !preview.isRecycled()) {
            float previewAspect = (float) preview.getWidth() / preview.getHeight();
            float photoAspect = full.width() / full.height();
            if (Math.abs(previewAspect / photoAspect - 1f) > 0.03f) preview = null;
        }
        Bitmap owned = copyPreview(preview);
        if (owned == null) {
            // Last resort for a software-decoded SDR image. Hardware HDR tile draws
            // reject a software Canvas; fail gracefully instead of crashing navigation.
            owned = captureVisible(view, visible);
            if (owned == null) return null;
            full = new RectF(visible);
        }
        int[] origin = new int[2];
        view.getLocationOnScreen(origin);
        visible.offset(origin[0], origin[1]);
        full.offset(origin[0], origin[1]);
        return new Snapshot(owned, visible, full);
    }

    private static boolean finite(RectF rect) {
        return Float.isFinite(rect.left) && Float.isFinite(rect.top)
                && Float.isFinite(rect.right) && Float.isFinite(rect.bottom);
    }

    @Nullable private static Bitmap copyPreview(@Nullable Bitmap preview) {
        if (preview == null || preview.isRecycled()) return null;
        Bitmap software = null;
        Bitmap result = null;
        try {
            // Glide owns the original. Do not retain it after its view is destroyed.
            software = preview.copy(Bitmap.Config.ARGB_8888, false);
            if (software == null) return null;
            int longest = Math.max(software.getWidth(), software.getHeight());
            if (longest <= MAX_SNAPSHOT_SIDE) return software;
            float scale = (float) MAX_SNAPSHOT_SIDE / longest;
            result = Bitmap.createScaledBitmap(software, Math.max(1, Math.round(software.getWidth() * scale)),
                    Math.max(1, Math.round(software.getHeight() * scale)), true);
            if (result != software) software.recycle();
            return result;
        } catch (RuntimeException | OutOfMemoryError failure) {
            if (software != null && software != result && !software.isRecycled()) software.recycle();
            if (result != null && !result.isRecycled()) result.recycle();
            return null;
        }
    }

    @Nullable private static Bitmap captureVisible(CustomSSIV view, RectF visible) {
        Bitmap result = null;
        try {
            float scale = Math.min(1f, MAX_SNAPSHOT_SIDE / Math.max(visible.width(), visible.height()));
            result = Bitmap.createBitmap(Math.max(1, Math.round(visible.width() * scale)),
                    Math.max(1, Math.round(visible.height() * scale)), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(result);
            canvas.scale(scale, scale);
            canvas.translate(-visible.left, -visible.top);
            view.draw(canvas);
            return result;
        } catch (RuntimeException | OutOfMemoryError failure) {
            if (result != null && !result.isRecycled()) result.recycle();
            return null;
        }
    }

    private static final class Snapshot {
        final Bitmap bitmap;
        final RectF visibleBounds;
        final RectF imageBounds;
        boolean claimed;
        Snapshot(Bitmap bitmap, RectF visibleBounds, RectF imageBounds) {
            this.bitmap = bitmap;
            this.visibleBounds = visibleBounds;
            this.imageBounds = imageBounds;
        }
        void recycle() { if (!bitmap.isRecycled()) bitmap.recycle(); }
    }

    private static final class PhotoDrawable extends Drawable {
        final Bitmap bitmap;
        final RectF tile;
        final RectF photo;
        final RectF fullTile;
        final RectF fullPhoto;
        final RectF clip = new RectF();
        final RectF image = new RectF();
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final Paint scrim = new Paint();
        float progress;
        PhotoDrawable(Bitmap bitmap, RectF tile, RectF photo, RectF fullTile, RectF fullPhoto) {
            this.bitmap = bitmap;
            this.tile = tile;
            this.photo = photo;
            this.fullTile = fullTile;
            this.fullPhoto = fullPhoto;
            scrim.setColor(Color.BLACK);
        }
        @Override public void draw(@NonNull Canvas canvas) {
            if (bitmap.isRecycled()) return;
            scrim.setAlpha(Math.round(255 * progress));
            canvas.drawRect(getBounds(), scrim);
            interpolate(clip, tile, photo, progress);
            interpolate(image, fullTile, fullPhoto, progress);
            int save = canvas.save();
            canvas.clipRect(clip);
            // Exactly one image draw. The image matrix and clip reveal the full photo
            // from the tile's center crop, preserving the viewer's pan/zoom endpoint.
            canvas.drawBitmap(bitmap, null, image, paint);
            canvas.restoreToCount(save);
        }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(@Nullable ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        private static void interpolate(RectF result, RectF from, RectF to, float amount) {
            result.set(from.left + (to.left - from.left) * amount,
                    from.top + (to.top - from.top) * amount,
                    from.right + (to.right - from.right) * amount,
                    from.bottom + (to.bottom - from.bottom) * amount);
        }
    }
}
