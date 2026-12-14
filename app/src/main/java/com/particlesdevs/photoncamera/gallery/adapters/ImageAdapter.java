package com.particlesdevs.photoncamera.gallery.adapters;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.exifinterface.media.ExifInterface;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestManager;
import com.particlesdevs.photoncamera.gallery.helper.CrawGlideModule;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.request.target.CustomViewTarget;
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation;
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool;
import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.target.Target;
import com.bumptech.glide.request.transition.Transition;
import com.bumptech.glide.signature.ObjectKey;
import com.davemorrissey.labs.subscaleview.ImageSource;
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView;
import com.davemorrissey.labs.subscaleview.decoder.SkiaPooledImageRegionDecoder;
import com.particlesdevs.photoncamera.gallery.compare.SSIVListener;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.helper.UltraHdrGalleryUtil;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.views.CustomSSIV;

import org.apache.commons.io.FileUtils;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Modernized adapter for ViewPager2 – tiled (real-gallery) approach.
 * All pages (SDR, HDR, DNG) use SubsamplingScaleImageView region tiling with sWidth = native dims:
 *   - memory is O(viewport) ~12-15 MB, independent of page count (no full-page cached bitmaps);
 *   - pan/zoom is full-image (no keyhole) because sWidth stays native;
 *   - HDR tiles use hardware bitmaps on gainmap-capable devices.
 * This keeps baseline memory low on 4 GB devices and makes swipe seamless via ±1 tile warm-up.
 */
public class ImageAdapter extends RecyclerView.Adapter<ImageAdapter.Holder> {
    // C: single shared pool (2 threads) vs 2×2 pools before — saves ~2 thread stacks (~2 MB) baseline and caps concurrency.
    private static final ExecutorService GALLERY_EXECUTOR = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "GalleryBg");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private final List<GalleryItem> galleryItemList;
    private final boolean[] hdrRequested;
    private final boolean[] hdrActive;
    private final boolean[] hdrAvailable;
    private final boolean[] hdrChecked;
    private final Map<Integer, Future<?>> pendingHdrTasks = new ConcurrentHashMap<>();
    private final Map<Integer, Future<?>> pendingHeaderTasks = new ConcurrentHashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, CustomSSIV> activeViews = new ConcurrentHashMap<>();
    // Application context used to decode previews independent of view attach state (fixes first-bind).
    private Context appContext;
    private RequestManager requests;
    private static final int PREVIEW_SIDE = 360;
    private Point getViewportSize() {
        if (appContext != null) {
            try {
                android.util.DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
                int w = dm.widthPixels;
                int h = dm.heightPixels;
                if (w > 0 && h > 0) return new Point(Math.max(w, h), Math.max(w, h)); // square viewport 1920 ensures portrait/landscape both fit
                // Fallback to max side to avoid aspect stretch
            } catch (Exception ignored) {}
        }
        return new Point(1920, 1920);
    }

    private Point getTargetViewportSize() {
        Point vp = getViewportSize();
        // Use display's longest side as bound – Glide fitCenter will preserve aspect.
        // Keep 1920 max side (≈11MB) for high-res but OOM-safe.
        int maxSide = Math.max(vp.x, vp.y);
        maxSide = Math.min(2048, Math.max(1080, maxSide));
        return new Point(maxSide, maxSide);
    }

    private ImageViewClickListener imageViewClickListener;
    private SSIVListener ssivListener;
    private SubsamplingScaleImageView.OnImageEventListener imageEventListener;
    private HdrStateListener hdrStateListener;

    public ImageAdapter(List<GalleryItem> galleryItemList) {
        this.galleryItemList = galleryItemList;
        int size = galleryItemList.size();
        this.hdrRequested = new boolean[size];
        this.hdrActive = new boolean[size];
        this.hdrAvailable = new boolean[size];
        this.hdrChecked = new boolean[size];
        setHasStableIds(true);
    }

    /**
     * Bind the application context once so preview decode never depends on whether a view is attached.
     */
    public void setImageLoader(Context context, RequestManager requests) {
        this.appContext = context.getApplicationContext();
        this.requests = requests;
    }

    private void prefetchHdrHeaders(Context context, int centerPos) {
        if (!UltraHdrGalleryUtil.isDeviceHdrCapable(context)) return;
        int start = Math.max(0, centerPos - 2);
        int end = Math.min(galleryItemList.size() - 1, centerPos + 2);
        for (int i = start; i <= end; i++) {
            if (galleryItemList.get(i).getFile().isBurstArchive()) continue;
            if (hdrChecked[i] || hdrRequested[i] || hdrAvailable[i]) continue;
            String ext = "";
            try { ext = FileUtils.getExtension(galleryItemList.get(i).getFile().getDisplayName()); } catch (Exception ignored) {}
            if ("dng".equalsIgnoreCase(ext)) {
                hdrChecked[i] = true;
                continue;
            }
            final int pos = i;
            Future<?> existing = pendingHeaderTasks.get(pos);
            if (existing != null && !existing.isDone()) continue;
            Uri uri = galleryItemList.get(pos).getFile().getFileUri();
            Future<?> f = GALLERY_EXECUTOR.submit(() -> {
                boolean candidate = UltraHdrGalleryUtil.isUltraHdrImage(appContext, uri);
                Runnable update = () -> {
                    pendingHeaderTasks.remove(pos);
                    hdrChecked[pos] = true;
                    hdrAvailable[pos] = candidate;
                };
                main.post(update);
            });
            pendingHeaderTasks.put(pos, f);
        }
    }

    @Override
    public long getItemId(int position) {
        if (position < 0 || position >= galleryItemList.size()) return RecyclerView.NO_ID;
        GalleryItem item = galleryItemList.get(position);
        if (item.getFile() != null) return item.getFile().getId();
        return position;
    }

    public void setSsivListener(SSIVListener ssivListener) { this.ssivListener = ssivListener; }
    public void setImageEventListener(SubsamplingScaleImageView.OnImageEventListener l) { this.imageEventListener = l; }
    public void setHdrStateListener(HdrStateListener l) { this.hdrStateListener = l; }
    public void setImageViewClickListener(ImageViewClickListener l) { this.imageViewClickListener = l; }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        if (viewType == 1) {
            View page = LayoutInflater.from(parent.getContext()).inflate(R.layout.gallery_archive_page, parent, false);
            TextView archive = page.findViewById(R.id.archive_description);
            Drawable icon = AppCompatResources.getDrawable(parent.getContext(), R.drawable.ic_photo_library);
            if (icon != null) {
                icon = icon.mutate();
                int size = Math.round(64 * parent.getResources().getDisplayMetrics().density);
                icon.setBounds(0, 0, size, size);
                icon.setTint(parent.getContext().getColor(R.color.cam_on_surface));
                archive.setCompoundDrawables(null, icon, null, null);
            }
            return new Holder(page);
        }
        CustomSSIV ssiv = new CustomSSIV(parent.getContext());
        ssiv.setId(View.generateViewId());
        ssiv.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return new Holder(ssiv);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder holder, int position) {
        GalleryItem item = galleryItemList.get(position);
        holder.bindClicks(imageViewClickListener);
        CustomSSIV ssiv = holder.ssiv;
        clearRawTarget(holder);
        TextView archive = holder.archive;
        RequestBuilder<Bitmap> preview;
        if (archive != null) {
            RequestManager loader = requests != null ? requests : Glide.with(ssiv);
            loader.clear(ssiv);
            archive.setText(archive.getContext().getString(R.string.burst_archive_placeholder,
                    item.getFile().getDisplayName(), android.text.format.Formatter.formatFileSize(archive.getContext(), item.getFile().getSize())));
            if (item.getFile().isZip()) return;
            preview = CrawGlideModule.request(loader, item.getFile());
        } else {
            ssiv.recycleIfNeeded();
            preview = previewRequest(item);
        }
        ssiv.setTag(position);
        if (ssivListener != null) {
            ssiv.setOnStateChangedListener(ssivListener);
            ssiv.setTouchCallBack(ssivListener);
        }
        ssiv.setOnImageEventListener(imageEventListener);
        preview.into(new CustomViewTarget<CustomSSIV, Bitmap>(ssiv) {
            @Override public void onResourceReady(@NonNull Bitmap bitmap, Transition<? super Bitmap> transition) {
                ssiv.setLoadingPreview(bitmap);
                if (archive == null) return;
                archive.setVisibility(View.GONE);
                ssiv.setVisibility(View.VISIBLE);
                ssiv.setContentDescription(item.getDisplayName());
                if (holder.attached) activeViews.put(position, ssiv);
                holder.updatePreviewZoom();
                // The embedded preview is already upright. Glide retains ownership until clear.
                ssiv.setImage(ImageSource.cachedBitmap(bitmap));
            }
            @Override protected void onResourceCleared(@Nullable Drawable placeholder) {
                ssiv.setLoadingPreview(null);
                if (archive == null) return;
                activeViews.remove(position, ssiv);
                ssiv.recycleIfNeeded();
                ssiv.setVisibility(View.INVISIBLE);
                ssiv.setContentDescription(null);
                archive.setVisibility(View.VISIBLE);
            }
            @Override public void onLoadFailed(@Nullable Drawable error) {
                onResourceCleared(error);
            }
        });
        if (archive != null) return;
        if ("RAW".equals(item.getMediaTypeTag())) {
            ssiv.setOrientation(SubsamplingScaleImageView.ORIENTATION_0);
            holder.rawTarget = new CustomTarget<Bitmap>() {
                @Override public void onResourceReady(@NonNull Bitmap bitmap, Transition<? super Bitmap> transition) {
                    if (holder.rawTarget == this) ssiv.setImage(ImageSource.cachedBitmap(bitmap));
                }

                @Override public void onLoadCleared(@Nullable Drawable placeholder) {
                    ssiv.recycleIfNeeded();
                }
            };
            rawRequest(item).into(holder.rawTarget);
            return;
        }
        // JPEG: restore EXIF orientation (DNG branch set ORIENTATION_0)
        ssiv.setOrientation(SubsamplingScaleImageView.ORIENTATION_USE_EXIF);
        loadTiledImage(ssiv, position, hdrActive[position]);
        // Prefetch headers for the neighbors so the next swipe knows HDR availability instantly.
        prefetchHdrHeaders(ssiv.getContext(), position);
    }

    @Override
    public void onViewAttachedToWindow(@NonNull Holder holder) {
        super.onViewAttachedToWindow(holder);
        holder.attached = true;
        if (holder.getSsiv() == null) return;
        int pos = holder.getBindingAdapterPosition();
        if (pos != RecyclerView.NO_POSITION) {
            activeViews.put(pos, holder.ssiv);
            if (holder.archive == null) prefetchHdrHeaders(holder.itemView.getContext(), pos);
        }
        Object tag = holder.ssiv.getTag();
        if (tag instanceof Integer) activeViews.put((Integer) tag, holder.ssiv);
    }

    @Override
    public void onViewDetachedFromWindow(@NonNull Holder holder) {
        super.onViewDetachedFromWindow(holder);
        holder.attached = false;
        Object tag = holder.ssiv.getTag();
        if (tag instanceof Integer) activeViews.remove(tag, holder.ssiv);
        int pos = holder.getBindingAdapterPosition();
        if (pos != RecyclerView.NO_POSITION) activeViews.remove(pos, holder.ssiv);
    }

    @Nullable
    public CustomSSIV getActiveSsiv(int position) {
        return activeViews.get(position);
    }

    /** The bound preview also supplies the EXIF panel backdrop. */
    @Nullable
    public Bitmap getPreviewBitmap(int position) {
        CustomSSIV view = activeViews.get(position);
        return view != null ? view.getLoadingPreview() : null;
    }

    private RequestBuilder<Bitmap> previewRequest(GalleryItem item) {
        return requests.asBitmap().load(item.getFile().getFileUri())
                .signature(new ObjectKey(item.getFile().getLastModified() + ":" + item.getFile().getSize()))
                .override(PREVIEW_SIDE).fitCenter().diskCacheStrategy(DiskCacheStrategy.RESOURCE);
    }

    public void preloadPreviews(int centerPos) {
        if (appContext == null) return;
        prefetchHdrHeaders(appContext, centerPos);
        for (int i = Math.max(0, centerPos - 2); i <= Math.min(galleryItemList.size() - 1, centerPos + 2); i++) {
            GalleryItem item = galleryItemList.get(i);
            if (item.getFile().isBurstArchive()) {
                if (!item.getFile().isZip()) CrawGlideModule.request(requests, item.getFile()).preload();
                continue;
            }
            if (activeViews.containsKey(i)) continue;
            previewRequest(item).preload(PREVIEW_SIDE, PREVIEW_SIDE);
            if ("RAW".equals(item.getMediaTypeTag()) && Math.abs(centerPos - i) <= 1) {
                rawRequest(item).preload();
            }
        }
    }

    private RequestBuilder<Bitmap> rawRequest(GalleryItem item) {
        Point size = getTargetViewportSize();
        Uri uri = item.getFile().getFileUri();
        return requests.asBitmap().load(uri)
                .signature(new ObjectKey(item.getFile().getLastModified() + ":" + item.getFile().getSize()))
                .override(size.x, size.y).format(DecodeFormat.PREFER_ARGB_8888)
                .transform(new DngOrientation(appContext, uri));
    }

    private void clearRawTarget(Holder holder) {
        if (holder.rawTarget == null) return;
        requests.clear(holder.rawTarget);
        holder.rawTarget = null;
    }

    /** Correct landscape RAW previews with portrait EXIF on Glide's decode worker. */
    private static final class DngOrientation extends BitmapTransformation {
        private final Context context;
        private final Uri uri;

        DngOrientation(Context context, Uri uri) {
            this.context = context;
            this.uri = uri;
        }

        @Override protected Bitmap transform(@NonNull BitmapPool pool, @NonNull Bitmap bitmap, int w, int h) {
            if (bitmap.getWidth() <= bitmap.getHeight()) return bitmap;
            try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
                if (stream != null) {
                    int degrees = new ExifInterface(stream).getRotationDegrees();
                    if (degrees == 90 || degrees == 270) {
                        return com.bumptech.glide.load.resource.bitmap.TransformationUtils.rotateImage(bitmap, degrees);
                    }
                }
            } catch (IOException | RuntimeException ignored) { }
            return bitmap;
        }

        @Override public void updateDiskCacheKey(@NonNull MessageDigest digest) {
            digest.update("PhotonCamera.DngOrientation.v1".getBytes(CHARSET));
        }
        @Override public boolean equals(Object other) { return other instanceof DngOrientation; }
        @Override public int hashCode() { return DngOrientation.class.getName().hashCode(); }
    }

    @Override
    public void onViewRecycled(@NonNull Holder holder) {
        super.onViewRecycled(holder);
        CustomSSIV ssiv = holder.ssiv;
        holder.bindClicks(null);
        holder.attached = false;
        clearRawTarget(holder);
        (requests != null ? requests : Glide.with(ssiv)).clear(ssiv);
        Object tag = ssiv.getTag();
        if (holder.archive == null && tag instanceof Integer) {
            int pos = (Integer) tag;
            Future<?> f = pendingHdrTasks.remove(pos);
            if (f != null) f.cancel(true);
            Future<?> hf = pendingHeaderTasks.remove(pos);
            if (hf != null) hf.cancel(true);
            hdrRequested[pos] = false;
        }
        ssiv.recycleIfNeeded();
        ssiv.setTag(null);
        ssiv.setOnImageEventListener(null);
        ssiv.setOnStateChangedListener((SubsamplingScaleImageView.OnStateChangedListener) null);
        ssiv.setTouchCallBack(null);
    }

    @Override
    public int getItemCount() { return galleryItemList.size(); }

    @Override
    public int getItemViewType(int position) {
        return galleryItemList.get(position).getFile().isBurstArchive() ? 1 : 0;
    }

    public boolean isHdrActive(int position) { return inBounds(position) && hdrActive[position]; }
    public boolean isHdrAvailable(int position) { return inBounds(position) && hdrAvailable[position]; }

    /**
     * Enable HDR for the position. Tiling keeps sWidth = native for both HDR and SDR, so we only
     * swap to the hardware (gainmap) decoder and set the window color mode. No full-page decode.
     */
    public void loadHdrForPosition(CustomSSIV scaleImageView, int position) {
        if (scaleImageView == null || !inBounds(position)) return;
        if (galleryItemList.get(position).getFile().isBurstArchive()) return;
        if (hdrRequested[position] || hdrActive[position]) return;
        Context ctx = scaleImageView.getContext();
        if (!UltraHdrGalleryUtil.isDeviceHdrCapable(ctx)) return;
        String ext = "";
        try { ext = FileUtils.getExtension(galleryItemList.get(position).getFile().getDisplayName()); } catch (Exception ignored) {}
        if ("dng".equalsIgnoreCase(ext)) return;
        hdrRequested[position] = true;
        if (hdrChecked[position] && hdrAvailable[position]) {
            activateHdr(scaleImageView, position);
            return;
        }
        if (hdrChecked[position] && !hdrAvailable[position]) {
            hdrRequested[position] = false;
            if (hdrStateListener != null) hdrStateListener.onHdrAvailabilityChanged(position, false);
            return;
        }
        Uri uri = galleryItemList.get(position).getFile().getFileUri();
        Future<?> f = GALLERY_EXECUTOR.submit(() -> {
            boolean candidate = UltraHdrGalleryUtil.isUltraHdrImage(appContext, uri);
            scaleImageView.post(() -> {
                if (!inBounds(position) || !hdrRequested[position] || !Integer.valueOf(position).equals(scaleImageView.getTag())) return;
                hdrRequested[position] = false;
                hdrChecked[position] = true;
                pendingHeaderTasks.remove(position);
                if (!candidate) {
                    hdrAvailable[position] = false;
                    if (hdrStateListener != null) hdrStateListener.onHdrAvailabilityChanged(position, false);
                    return;
                }
                hdrAvailable[position] = true;
                if (hdrStateListener != null) hdrStateListener.onHdrAvailabilityChanged(position, true);
                activateHdr(scaleImageView, position);
            });
        });
        pendingHdrTasks.put(position, f);
        prefetchHdrHeaders(ctx, position);
    }

    private void loadTiledImage(CustomSSIV view, int position, boolean hdr) {
        // SSIV maps EXIF rotation onto stored pixel coordinates for every tile.
        Bitmap.Config config = hdr ? Bitmap.Config.HARDWARE : Bitmap.Config.ARGB_8888;
        view.setRegionDecoderFactory(() -> new SkiaPooledImageRegionDecoder(config));
        view.setImage(ImageSource.uri(galleryItemList.get(position).getFile().getFileUri()));
    }

    private void activateHdr(CustomSSIV scaleImageView, int position) {
        if (!inBounds(position)) return;
        float curScale = scaleImageView.isReady() ? scaleImageView.getScale() : scaleImageView.getMinScale();
        android.graphics.PointF curCenter = scaleImageView.getCenter();
        loadTiledImage(scaleImageView, position, true);
        if (curCenter != null && curScale > 0) {
            final float s = curScale;
            final android.graphics.PointF c = new android.graphics.PointF(curCenter.x, curCenter.y);
            scaleImageView.post(() -> {
                try { scaleImageView.setScaleAndCenter(s, c); } catch (Exception ignored) {}
            });
        }
        hdrActive[position] = true;
        hdrRequested[position] = false;
        if (hdrStateListener != null) hdrStateListener.onHdrStateChanged(position, true);
    }

    public void releaseHdrForPosition(CustomSSIV scaleImageView, int position) {
        if (!inBounds(position)) return;
        Future<?> f = pendingHdrTasks.remove(position);
        if (f != null) f.cancel(true);
        boolean wasActive = hdrActive[position];
        hdrRequested[position] = false;
        hdrActive[position] = false;
        if (wasActive && scaleImageView != null) {
            // Tiling keeps sWidth = native for SDR too, so scale/center preserved directly.
            float curScale = scaleImageView.isReady() ? scaleImageView.getScale() : scaleImageView.getMinScale();
            android.graphics.PointF curCenter = scaleImageView.getCenter();
            loadTiledImage(scaleImageView, position, false);
            if (curCenter != null && curScale > 0) {
                final float s = curScale;
                final android.graphics.PointF c = new android.graphics.PointF(curCenter.x, curCenter.y);
                scaleImageView.post(() -> {
                    try { scaleImageView.setScaleAndCenter(s, c); } catch (Exception ignored) {}
                });
            }
            if (hdrStateListener != null) hdrStateListener.onHdrStateChanged(position, false);
        }
    }

    private boolean inBounds(int position) { return position >= 0 && position < galleryItemList.size(); }

    public static class Holder extends RecyclerView.ViewHolder {
        public final CustomSSIV ssiv;
        private final TextView archive;
        private boolean attached;
        private Target<Bitmap> rawTarget;
        Holder(CustomSSIV ssiv) { super(ssiv); this.ssiv = ssiv; archive = null; }
        Holder(View page) {
            super(page);
            archive = page.findViewById(R.id.archive_description);
            ssiv = page.findViewById(R.id.archive_preview);
            ssiv.setOrientation(SubsamplingScaleImageView.ORIENTATION_0);
            ssiv.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updatePreviewZoom());
        }

        // A small preview can already exceed SSIV's default maximum at fit-to-screen.
        private void updatePreviewZoom() {
            Bitmap bitmap = ssiv.getLoadingPreview();
            if (bitmap == null || ssiv.getWidth() == 0 || ssiv.getHeight() == 0) return;
            float fit = Math.min((float) ssiv.getWidth() / bitmap.getWidth(),
                    (float) ssiv.getHeight() / bitmap.getHeight());
            ssiv.setMaxScale(8f * fit);
            ssiv.setDoubleTapZoomScale(2f * fit);
        }

        @Nullable public CustomSSIV getSsiv() { return ssiv.getVisibility() == View.VISIBLE ? ssiv : null; }

        private float tapFraction;
        private long tapTime;

        private void bindClicks(@Nullable ImageViewClickListener listener) {
            tapFraction = Float.NaN;
            bindClicks(ssiv, listener);
            if (archive != null) bindClicks(itemView, listener);
        }

        private void bindClicks(View target, @Nullable ImageViewClickListener listener) {
            // Observe only: SSIV decides when a single tap is confirmed, after double-tap zoom is ruled out.
            target.setOnTouchListener(listener == null ? null : (view, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_UP && view.getWidth() > 0) {
                    tapFraction = event.getX() / view.getWidth();
                    tapTime = event.getEventTime();
                } else {
                    tapFraction = Float.NaN;
                }
                return false;
            });
            target.setOnClickListener(listener == null ? null : view -> {
                // Keyboard and accessibility clicks have no tap location.
                int timeout = ViewConfiguration.getDoubleTapTimeout() + ViewConfiguration.getTapTimeout();
                float x = SystemClock.uptimeMillis() - tapTime <= timeout ? tapFraction : Float.NaN;
                tapFraction = Float.NaN;
                listener.onImageViewClicked(getBindingAdapterPosition(), x);
            });
        }
    }

    public interface ImageViewClickListener { void onImageViewClicked(int position, float tapFraction); }
    public interface HdrStateListener {
        void onHdrStateChanged(int position, boolean isHdr);
        void onHdrAvailabilityChanged(int position, boolean isUltraHdr);
    }
}
