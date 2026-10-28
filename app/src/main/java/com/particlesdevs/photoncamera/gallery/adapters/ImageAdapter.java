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
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestManager;
import com.particlesdevs.photoncamera.gallery.helper.CrawGlideModule;
import com.bumptech.glide.RequestBuilder;
import com.bumptech.glide.request.RequestOptions;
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
import com.particlesdevs.photoncamera.gallery.helper.GalleryExecutors;
import com.particlesdevs.photoncamera.gallery.helper.P3TiledRegionDecoder;
import com.particlesdevs.photoncamera.gallery.helper.UltraHdrGalleryUtil;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.views.CustomSSIV;
import com.particlesdevs.photoncamera.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;

/**
 * Modernized adapter for ViewPager2 – tiled (real-gallery) approach.
 * All pages (SDR, HDR, DNG) use SubsamplingScaleImageView region tiling with sWidth = native dims:
 *   - memory is O(viewport) ~12-15 MB, independent of page count (no full-page cached bitmaps);
 *   - pan/zoom is full-image (no keyhole) because sWidth stays native;
 *   - HDR tiles use hardware bitmaps on gainmap-capable devices.
 * This keeps baseline memory low on 4 GB devices and makes swipe seamless via ±1 tile warm-up.
 */
public class ImageAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
    private static final String TAG = "ImageAdapter";
    public static final int VIEW_TYPE_IMAGE = 0;
    public static final int VIEW_TYPE_VIDEO = 1;
    public static final int VIEW_TYPE_ARCHIVE = 2;
    // Header scans and preview/DNG decodes run on separate shared queues
    // (GalleryExecutors) so a 64 KB scan for a neighbour cannot delay the
    // decode of the page being shown.

    private final List<GalleryItem> galleryItemList;
    private final boolean[] hdrRequested;
    private final boolean[] hdrActive;
    private final boolean[] hdrAvailable;
    private final boolean[] hdrChecked;
    /** Preview-decode result: the contents use a non-sRGB wide-gamut space. */
    private final boolean[] wideGamut;
    private P3StateListener p3StateListener;
    private final Map<Integer, Future<?>> pendingHdrTasks = new ConcurrentHashMap<>();
    private final Map<Integer, Future<?>> pendingHeaderTasks = new ConcurrentHashMap<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, CustomSSIV> activeViews = new ConcurrentHashMap<>();
    // Video playback (single shared ExoPlayer attached to the selected page).
    private final Map<Integer, VideoHolder> activeVideoHolders = new ConcurrentHashMap<>();
    private ExoPlayer videoPlayer;
    private int currentVideoPosition = RecyclerView.NO_POSITION;
    private long currentVideoMediaId = Long.MIN_VALUE;
    private VideoPlaybackListener videoPlaybackListener;

    /** Notified when video playback starts/stops so chrome can follow it. */
    public interface VideoPlaybackListener {
        void onVideoPlayingChanged(int position, boolean playing);
    }

    public void setVideoPlaybackListener(VideoPlaybackListener listener) {
        this.videoPlaybackListener = listener;
    }
    // Application context used to decode previews independent of view attach state (fixes first-bind).
    private Context appContext;
    private RequestManager requests;
    private static final int PREVIEW_SIDE = 360;
    /** Placeholder frame ceiling for video pages (the player takes over on play). */
    private static final int VIDEO_THUMBNAIL_MAX_PX = 1280;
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
        this.wideGamut = new boolean[size];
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
        if (isVideoPosition(centerPos)) return;
        int start = Math.max(0, centerPos - 2);
        int end = Math.min(galleryItemList.size() - 1, centerPos + 2);
        for (int i = start; i <= end; i++) {
            if (galleryItemList.get(i).getFile().isBurstArchive()) continue;
            if (hdrChecked[i] || hdrRequested[i] || hdrAvailable[i]) continue;
            String ext = "";
            try { ext = galleryItemList.get(i).getFile().getExtension(); } catch (Exception ignored) {}
            if ("dng".equalsIgnoreCase(ext)) {
                hdrChecked[i] = true;
                continue;
            }
            final int pos = i;
            Future<?> existing = pendingHeaderTasks.get(pos);
            if (existing != null && !existing.isDone()) continue;
            Uri uri = galleryItemList.get(pos).getFile().getFileUri();
            Future<?> f = GalleryExecutors.headers().submit(() -> {
                UltraHdrGalleryUtil.HeaderState state = UltraHdrGalleryUtil.scanHeader(
                        context.getApplicationContext(), uri);
                Runnable update = () -> {
                    pendingHeaderTasks.remove(pos);
                    hdrChecked[pos] = true;
                    hdrAvailable[pos] = state.ultraHdr;
                    if (state.wideGamut != wideGamut[pos]) {
                        wideGamut[pos] = state.wideGamut;
                        CustomSSIV bound = activeViews.get(pos);
                        if (bound != null && bound.getTag() instanceof Integer
                                && (Integer) bound.getTag() == pos) {
                            applyDecoder(bound, pos, hdrActive[pos]);
                            bound.setImage(ImageSource.uri(galleryItemList.get(pos).getFile().getFileUri()));
                        }
                        P3StateListener listener = p3StateListener;
                        if (listener != null) listener.onP3StateChanged(pos, state.wideGamut);
                    }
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
        // Image and video MediaStore id spaces can collide: fold the content
        // URI (images vs videos table) into the stable id.
        if (item.getFile() != null && item.getFile().getFileUri() != null) {
            return (((long) item.getFile().getFileUri().hashCode()) << 32)
                    | (item.getFile().getId() & 0xffffffffL);
        }
        return position;
    }

    public void setSsivListener(SSIVListener ssivListener) { this.ssivListener = ssivListener; }
    public void setImageEventListener(SubsamplingScaleImageView.OnImageEventListener l) { this.imageEventListener = l; }
    public void setHdrStateListener(HdrStateListener l) { this.hdrStateListener = l; }
    public void setP3StateListener(P3StateListener l) { this.p3StateListener = l; }
    public void setImageViewClickListener(ImageViewClickListener l) { this.imageViewClickListener = l; }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        if (viewType == VIEW_TYPE_VIDEO) {
            View view = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_gallery_video_page, parent, false);
            return new VideoHolder(view);
        }
        if (viewType == VIEW_TYPE_ARCHIVE) {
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
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        if (holder instanceof VideoHolder) {
            bindVideoHolder((VideoHolder) holder, position);
            return;
        }
        Holder imageHolder = (Holder) holder;
        GalleryItem item = galleryItemList.get(position);
        imageHolder.bindClicks(imageViewClickListener);
        CustomSSIV ssiv = imageHolder.ssiv;
        clearRawTarget(imageHolder);
        TextView archive = imageHolder.archive;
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
                if (imageHolder.attached) activeViews.put(position, ssiv);
                imageHolder.updatePreviewZoom();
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
            imageHolder.rawTarget = new CustomTarget<Bitmap>() {
                @Override public void onResourceReady(@NonNull Bitmap bitmap, Transition<? super Bitmap> transition) {
                    if (imageHolder.rawTarget == this) ssiv.setImage(ImageSource.cachedBitmap(bitmap));
                }

                @Override public void onLoadCleared(@Nullable Drawable placeholder) {
                    ssiv.recycleIfNeeded();
                }
            };
            rawRequest(item).into(imageHolder.rawTarget);
            return;
        }
        // JPEG: restore EXIF orientation (DNG branch set ORIENTATION_0)
        ssiv.setOrientation(SubsamplingScaleImageView.ORIENTATION_USE_EXIF);
        loadTiledImage(ssiv, position, hdrActive[position]);
        // Prefetch headers for the neighbors so the next swipe knows HDR availability instantly.
        prefetchHdrHeaders(ssiv.getContext(), position);
    }

    @Override
    public void onViewAttachedToWindow(@NonNull RecyclerView.ViewHolder holder) {
        super.onViewAttachedToWindow(holder);
        if (holder instanceof VideoHolder) {
            VideoHolder vh = (VideoHolder) holder;
            int pos = vh.getBindingAdapterPosition();
            if (pos == RecyclerView.NO_POSITION && vh.itemView.getTag() instanceof Integer) {
                pos = (Integer) vh.itemView.getTag();
            }
            if (pos != RecyclerView.NO_POSITION) {
                activeVideoHolders.put(pos, vh);
                if (pos == currentVideoPosition) attachPlayerToHolder(vh);
            }
            return;
        }
        Holder imageHolder = (Holder) holder;
        imageHolder.attached = true;
        if (imageHolder.getSsiv() == null) return;
        int pos = imageHolder.getBindingAdapterPosition();
        if (pos != RecyclerView.NO_POSITION) {
            activeViews.put(pos, imageHolder.ssiv);
            if (imageHolder.archive == null) prefetchHdrHeaders(imageHolder.itemView.getContext(), pos);
        }
        Object tag = imageHolder.ssiv.getTag();
        if (tag instanceof Integer) activeViews.put((Integer) tag, imageHolder.ssiv);
    }

    @Override
    public void onViewDetachedFromWindow(@NonNull RecyclerView.ViewHolder holder) {
        super.onViewDetachedFromWindow(holder);
        if (holder instanceof VideoHolder) {
            VideoHolder vh = (VideoHolder) holder;
            if (vh.playerView != null && vh.playerView.getPlayer() != null) {
                vh.playerView.setPlayer(null);
            }
            activeVideoHolders.values().remove(vh);
            Object vtag = vh.itemView.getTag();
            if (vtag instanceof Integer) activeVideoHolders.remove((Integer) vtag);
            int vpos = vh.getBindingAdapterPosition();
            if (vpos != RecyclerView.NO_POSITION) activeVideoHolders.remove(vpos);
            return;
        }
        Holder imageHolder = (Holder) holder;
        imageHolder.attached = false;
        if (imageHolder.ssiv == null) return;
        Object tag = imageHolder.ssiv.getTag();
        if (tag instanceof Integer) activeViews.remove((Integer) tag, imageHolder.ssiv);
        int pos = imageHolder.getBindingAdapterPosition();
        if (pos != RecyclerView.NO_POSITION) activeViews.remove(pos, imageHolder.ssiv);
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
            if (isVideoPosition(i)) continue;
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
    public void onViewRecycled(@NonNull RecyclerView.ViewHolder holder) {
        super.onViewRecycled(holder);
        if (holder instanceof VideoHolder) {
            VideoHolder vh = (VideoHolder) holder;
            if (vh.playerView != null && vh.playerView.getPlayer() != null) {
                vh.playerView.setPlayer(null);
            }
            activeVideoHolders.values().remove(vh);
            Object vtag = vh.itemView.getTag();
            if (vtag instanceof Integer) activeVideoHolders.remove((Integer) vtag);
            return;
        }
        Holder imageHolder = (Holder) holder;
        CustomSSIV ssiv = imageHolder.ssiv;
        imageHolder.bindClicks(null);
        imageHolder.attached = false;
        clearRawTarget(imageHolder);
        (requests != null ? requests : Glide.with(ssiv)).clear(ssiv);
        Object tag = ssiv.getTag();
        if (imageHolder.archive == null && tag instanceof Integer) {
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
        if (isVideoPosition(position)) return VIEW_TYPE_VIDEO;
        return galleryItemList.get(position).getFile().isBurstArchive() ? VIEW_TYPE_ARCHIVE : VIEW_TYPE_IMAGE;
    }

    public boolean isVideoPosition(int position) {
        return inBounds(position) && galleryItemList.get(position).isVideo();
    }

    public boolean isHdrActive(int position) { return inBounds(position) && hdrActive[position]; }
    public boolean isHdrAvailable(int position) { return inBounds(position) && hdrAvailable[position]; }
    public boolean isWideGamut(int position) { return inBounds(position) && wideGamut[position]; }

    /**
     * Enable HDR for the position. Tiling keeps sWidth = native for both HDR and SDR, so we only
     * swap to the hardware (gainmap) decoder and set the window color mode. No full-page decode.
     */
    public void loadHdrForPosition(CustomSSIV scaleImageView, int position) {
        if (scaleImageView == null || !inBounds(position) || isVideoPosition(position)) return;
        if (galleryItemList.get(position).getFile().isBurstArchive()) return;
        if (hdrRequested[position] || hdrActive[position]) return;
        Context ctx = scaleImageView.getContext();
        if (!UltraHdrGalleryUtil.isDeviceHdrCapable(ctx)) return;
        String ext = "";
        try { ext = galleryItemList.get(position).getFile().getExtension(); } catch (Exception ignored) {}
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
        Future<?> f = GalleryExecutors.headers().submit(() -> {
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
        applyDecoder(view, position, hdr);
        view.setImage(ImageSource.uri(galleryItemList.get(position).getFile().getFileUri()));
    }

    /**
     * Chooses the region decoder for a page. Wide-gamut and HDR sources need
     * ImageDecoder's per-tile color-space preservation; ordinary SDR keeps
     * the faster Skia/BitmapRegionDecoder path.
     */
    private void applyDecoder(CustomSSIV view, int position, boolean hdr) {
        if (!inBounds(position)) return;
        if (wideGamut[position] || hdr) {
            view.setRegionDecoderFactory(() -> new P3TiledRegionDecoder(hdr));
        } else {
            view.setRegionDecoderClass(SkiaPooledImageRegionDecoder.class);
        }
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

    public static class VideoHolder extends RecyclerView.ViewHolder {
        public final PlayerView playerView;
        public final android.widget.ImageView thumbnail;
        public final android.widget.ImageView playButton;
        VideoHolder(View itemView) {
            super(itemView);
            this.playerView = itemView.findViewById(R.id.video_player_view);
            this.thumbnail = itemView.findViewById(R.id.video_thumbnail);
            this.playButton = itemView.findViewById(R.id.video_play_button);
        }
    }

    /**
     * Binds a video page: shows a Glide frame thumbnail under the player and
     * attaches the shared player if this page is the selected one.
     */
    private void bindVideoHolder(VideoHolder holder, int position) {
        holder.itemView.setTag(position);
        if (holder.playerView != null) {
            holder.playerView.setPlayer(null);
            if (position == currentVideoPosition) attachPlayerToHolder(holder);
        }
        if (holder.playButton != null) {
            holder.playButton.setVisibility(isVideoPlaying(position) ? View.GONE : View.VISIBLE);
            holder.playButton.setOnClickListener(v -> toggleVideoPlayback(position));
        }
        if (holder.thumbnail != null && inBounds(position)) {
            GalleryItem item = galleryItemList.get(position);
            if (item.getFile() != null && item.getFile().getFileUri() != null) {
                try {
                    // The thumbnail only stands in until playback starts: cap it
                    // at screen-ish size instead of decoding a full frame.
                    int side = Math.min(VIDEO_THUMBNAIL_MAX_PX, getViewportSize().x);
                    Glide.with(holder.thumbnail)
                            .asBitmap()
                            .load(item.getFile().getFileUri())
                            .apply(new RequestOptions()
                                    .override(side, side)
                                    .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
                                    .signature(new ObjectKey(item.getFile().getDisplayName()
                                            + item.getFile().getLastModified())))
                            .into(holder.thumbnail);
                } catch (Exception ignored) {}
            }
        }
    }

    private ExoPlayer ensureVideoPlayer(Context context) {
        if (videoPlayer == null) {
            videoPlayer = new ExoPlayer.Builder(context.getApplicationContext()).build();
            videoPlayer.addListener(new Player.Listener() {
                @Override
                public void onPlayerError(PlaybackException error) {
                    Log.w(TAG, "video playback error", error);
                }

                @Override
                public void onIsPlayingChanged(boolean isPlaying) {
                    updatePlayOverlay(currentVideoPosition);
                    if (videoPlaybackListener != null) {
                        videoPlaybackListener.onVideoPlayingChanged(currentVideoPosition, isPlaying);
                    }
                }

                @Override
                public void onPlaybackStateChanged(int playbackState) {
                    if (playbackState == Player.STATE_ENDED) {
                        updatePlayOverlay(currentVideoPosition);
                        if (videoPlaybackListener != null) {
                            videoPlaybackListener.onVideoPlayingChanged(currentVideoPosition, false);
                        }
                    }
                }
            });
        }
        return videoPlayer;
    }

    private void updatePlayOverlay(int position) {
        VideoHolder holder = activeVideoHolders.get(position);
        if (holder == null || holder.playButton == null) return;
        holder.playButton.setVisibility(isVideoPlaying(position) ? View.GONE : View.VISIBLE);
    }

    /** Bottom inset for the player controller so it clears the gallery chrome. */
    private int pendingControllerInset;
    public void setVideoControllerBottomInset(int position, int bottomInsetPx) {
        pendingControllerInset = bottomInsetPx;
        VideoHolder holder = activeVideoHolders.get(position);
        if (holder == null || holder.playerView == null) return;
        View controller = holder.playerView.findViewById(androidx.media3.ui.R.id.exo_controller);
        if (controller != null) {
            controller.setPadding(controller.getPaddingLeft(), controller.getPaddingTop(),
                    controller.getPaddingRight(), bottomInsetPx);
        }
    }

    private void attachPlayerToHolder(VideoHolder holder) {
        if (holder == null || holder.playerView == null || videoPlayer == null) return;
        if (holder.playerView.getPlayer() != videoPlayer) {
            holder.playerView.setPlayer(videoPlayer);
        }
        View controller = holder.playerView.findViewById(androidx.media3.ui.R.id.exo_controller);
        if (controller != null) {
            controller.setPadding(controller.getPaddingLeft(), controller.getPaddingTop(),
                    controller.getPaddingRight(), pendingControllerInset);
        }
    }

    /**
     * Prepares the video at {@code position} without playing (no-op for
     * images). The shared player is re-pointed at the new media and attached
     * to the holder when it is bound/attached; the user starts playback via
     * the play overlay or the controller.
     */
    public void prepareVideoAt(int position) {
        if (!isVideoPosition(position)) return;
        Context context = appContext;
        if (context == null) {
            for (VideoHolder vh : activeVideoHolders.values()) {
                if (vh != null && vh.itemView.getContext() != null) {
                    context = vh.itemView.getContext().getApplicationContext();
                    break;
                }
            }
        }
        if (context == null) return;
        GalleryItem item = galleryItemList.get(position);
        if (item.getFile() == null || item.getFile().getFileUri() == null) return;
        ExoPlayer player = ensureVideoPlayer(context);
        long mediaId = item.getFile().getId();
        if (currentVideoPosition != position || currentVideoMediaId != mediaId) {
            player.setMediaItem(MediaItem.fromUri(item.getFile().getFileUri()));
            player.prepare();
            currentVideoPosition = position;
            currentVideoMediaId = mediaId;
        }
        VideoHolder holder = activeVideoHolders.get(position);
        if (holder != null) attachPlayerToHolder(holder);
        player.setPlayWhenReady(false);
        updatePlayOverlay(position);
    }

    /** Toggles playback of the video at {@code position} (play overlay/controller). */
    public void toggleVideoPlayback(int position) {
        if (!isVideoPosition(position)) return;
        if (videoPlayer == null || currentVideoPosition != position) {
            prepareVideoAt(position);
        }
        if (videoPlayer.isPlaying()) {
            videoPlayer.pause();
        } else {
            if (videoPlayer.getPlaybackState() == Player.STATE_ENDED) {
                videoPlayer.seekTo(0);
            }
            VideoHolder holder = activeVideoHolders.get(position);
            if (holder != null) attachPlayerToHolder(holder);
            videoPlayer.setPlayWhenReady(true);
            videoPlayer.play();
        }
        updatePlayOverlay(position);
    }

    /** Pauses video playback, keeping the player for the next selection. */
    public void pauseVideo() {
        if (videoPlayer != null) {
            try {
                videoPlayer.pause();
            } catch (Exception ignored) {}
        }
    }

    /** Detaches the player from any holder and stops playback on page change. */
    public void stopVideo() {
        currentVideoPosition = RecyclerView.NO_POSITION;
        if (videoPlayer != null) {
            try {
                videoPlayer.stop();
                videoPlayer.clearMediaItems();
            } catch (Exception ignored) {}
            currentVideoMediaId = Long.MIN_VALUE;
        }
        for (VideoHolder vh : activeVideoHolders.values()) {
            if (vh == null) continue;
            if (vh.playerView != null) vh.playerView.setPlayer(null);
            if (vh.playButton != null) vh.playButton.setVisibility(View.VISIBLE);
        }
    }

    /** Releases the shared video player. Call from fragment onDestroyView. */
    public void releaseVideoPlayer() {
        stopVideo();
        if (videoPlayer != null) {
            try {
                videoPlayer.release();
            } catch (Exception ignored) {}
            videoPlayer = null;
        }
        activeVideoHolders.clear();
    }

    public boolean isVideoPlaying(int position) {
        return videoPlayer != null && currentVideoPosition == position && videoPlayer.isPlaying();
    }

    public interface ImageViewClickListener { void onImageViewClicked(int position, float tapFraction); }
    public interface HdrStateListener {
        void onHdrStateChanged(int position, boolean isHdr);
        void onHdrAvailabilityChanged(int position, boolean isUltraHdr);
    }

    public interface P3StateListener {
        void onP3StateChanged(int position, boolean wideGamut);
    }
}
