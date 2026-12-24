package com.particlesdevs.photoncamera.gallery.viewmodel;


import android.app.Application;
import android.content.ContentResolver;
import android.content.res.Resources;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.util.LruCache;

import androidx.annotation.Nullable;
import androidx.lifecycle.AndroidViewModel;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.gallery.files.MediaFile;
import com.particlesdevs.photoncamera.gallery.model.ExifDialogModel;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.views.Histogram;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The View Model class which updates the {@link ExifDialogModel}
 */
public class ExifDialogViewModel extends AndroidViewModel {
    private static final int CACHE_SIZE = 12;
    private volatile LruCache<GalleryItem, GalleryExif> cache = new LruCache<>(CACHE_SIZE);
    private Future<?> pendingNeighbors;
    private final ExifDialogModel exifDialogModel;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /**
     * Guards model updates against swipe races: each request bumps the
     * generation and only the latest generation may publish its data, so a
     * slow parse for a previous image can never overwrite the current one.
     */
    private int exifGeneration;
    private final ExecutorService metadata = Executors.newSingleThreadExecutor();
    private Future<?> pendingMetadata;
    /** Guards histogram loads against swipe races, same as above. */
    private int histogramGeneration;
    /** Single histogram computer for this ViewModel; owns its decode/analysis worker. */
    private Histogram histogram;

    public ExifDialogViewModel(Application application) {
        super(application);
        this.exifDialogModel = new ExifDialogModel();
    }

    public ExifDialogModel getExifDataModel() {
        return exifDialogModel;
    }

    public void invalidateAfterEdit() {
        ++exifGeneration;
        cache = new LruCache<>(CACHE_SIZE);
    }

    public void showSelection(MediaFile file) {
        cancelPendingMetadata();
        applyExifData(file, null);
        if (file.isBurstArchive()) {
            invalidatePendingHistogram();
            exifDialogModel.setHistogramModel(null);
        }
    }

    public void cancelPendingMetadata() {
        ++exifGeneration;
        if (pendingMetadata != null) pendingMetadata.cancel(true);
        if (pendingNeighbors != null) pendingNeighbors.cancel(false);
    }

    /**
     * Parses file details on the shared gallery IO thread and applies them to
     * the model on the main thread. Never touches the disk on the UI thread.
     *
     * @param knownDimensions dimensions already decoded for this file (e.g. the
     *                        viewer's preview cache), {@code null} to decode
     *                        bounds when the file has no EXIF dimensions
     */
    public void updateModel(ContentResolver contentResolver, GalleryItem item,
                            @Nullable Point knownDimensions) {
        updateModel(contentResolver, item, knownDimensions, null);
    }

    /**
     * Variant with a main-thread callback that runs once the model actually
     * holds this item's data (so callers can sync dependent UI without racing
     * the background parse).
     */
    public void updateModel(ContentResolver contentResolver, GalleryItem item,
                            @Nullable Point knownDimensions, @Nullable Runnable onApplied) {
        cancelPendingMetadata();
        final int generation = exifGeneration;
        GalleryExif cached = cache.get(item);
        if (cached != null) {
            applyExifData(item.getFile(), cached);
            if (onApplied != null) onApplied.run();
            return;
        }
        pendingMetadata = metadata.submit(() -> {
            GalleryExif data = load(contentResolver, item, knownDimensions);
            mainHandler.post(() -> {
                if (generation != exifGeneration) return;
                applyExifData(item.getFile(), data);
                if (onApplied != null) onApplied.run();
            });
        });
    }

    /**
     * Reads video-specific metadata (duration and frame size) off the main
     * thread and applies it to the EXIF panel in place of photo EXIF tags.
     */
    public void updateVideoModel(GalleryItem item) {
        updateVideoModel(item, null);
    }

    public void updateVideoModel(GalleryItem item, @Nullable Runnable onApplied) {
        final int generation = ++exifGeneration;
        if (pendingMetadata != null) pendingMetadata.cancel(false);
        if (pendingNeighbors != null) pendingNeighbors.cancel(false);
        pendingMetadata = metadata.submit(() -> {
            String duration = "";
            String width = null;
            String height = null;
            android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
            try {
                retriever.setDataSource(getApplication(), item.getFile().getFileUri());
                String ms = retriever.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (ms != null) {
                    long totalSeconds = Long.parseLong(ms) / 1000;
                    duration = String.format(java.util.Locale.US, "%02d:%02d",
                            totalSeconds / 60, totalSeconds % 60);
                }
                width = retriever.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                height = retriever.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            } catch (Exception ignored) {
            } finally {
                try {
                    retriever.release();
                } catch (Exception ignored) {}
            }
            final String videoDuration = duration;
            final String videoWidth = width;
            final String videoHeight = height;
            mainHandler.post(() -> {
                if (generation != exifGeneration) return;
                applyVideoData(item.getFile(), videoDuration, videoWidth, videoHeight);
                if (onApplied != null) onApplied.run();
            });
        });
    }

    /** Runs on the main thread. */
    private void applyVideoData(MediaFile file, String duration, String width, String height) {
        exifDialogModel.setTitle(file.getAbsolutePath());
        exifDialogModel.setRes(width != null && height != null ? height + "x" + width : "");
        exifDialogModel.setDevice("");
        exifDialogModel.setDate("");
        exifDialogModel.setExposure(duration);
        exifDialogModel.setIso("");
        exifDialogModel.setFnum("");
        exifDialogModel.setFocal("");
        exifDialogModel.setFile_size(Formatter.formatFileSize(getApplication(), file.getSize()));
        String megapixels = "";
        try {
            megapixels = getApplication().getString(R.string.gallery_exif_megapixels,
                    Double.parseDouble(width) * Double.parseDouble(height) / 1E6);
        } catch (Exception ignored) {}
        exifDialogModel.setRes_mp(megapixels);
        exifDialogModel.setDescription("");
        exifDialogModel.setMiniText(file.getDisplayName() + "\n" + getApplication().getString(R.string.mode_video)
                + (duration.isEmpty() ? "" : " | " + duration));
        exifDialogModel.notifyChange();
    }

    private GalleryExif load(ContentResolver resolver, GalleryItem item, @Nullable Point dimensions) {
        LruCache<GalleryItem, GalleryExif> currentCache = cache;
        GalleryExif data = currentCache.get(item);
        if (data == null) {
            MediaFile file = item.getFile();
            Resources resources = getApplication().getResources();
            data = file.isBurstArchive()
                    ? GalleryExif.readArchive(resources, resolver, file.getFileUri(), file.getDisplayName())
                    : GalleryExif.read(resources, resolver, file.getFileUri(), dimensions);
            if (data != null && !Thread.currentThread().isInterrupted()) currentCache.put(item, data);
        }
        return data;
    }

    public void preloadNeighbors(@Nullable GalleryItem previous, @Nullable GalleryItem next) {
        if (pendingNeighbors != null) pendingNeighbors.cancel(false);
        pendingNeighbors = metadata.submit(() -> {
            ContentResolver resolver = getApplication().getContentResolver();
            if (previous != null && !previous.getFile().isBurstArchive()) load(resolver, previous, null);
            if (next != null && !next.getFile().isBurstArchive()) load(resolver, next, null);
        });
    }

    /** Runs on the main thread. */
    private void applyExifData(MediaFile imageFile, @Nullable GalleryExif data) {
        boolean archive = imageFile.isBurstArchive();
        exifDialogModel.setTitle(archive ? imageFile.getDisplayName() : imageFile.getAbsolutePath());
        if (data == null) data = new GalleryExif();
        exifDialogModel.setRes(data.width != null && data.length != null
                ? (archive ? data.width + "x" + data.length : data.length + "x" + data.width) : "");
        String make = data.make == null ? "" : data.make;
        String model = data.model == null ? "" : data.model;
        exifDialogModel.setDevice((make + " " + model).trim());
        exifDialogModel.setDate(getDateText(data.date));
        exifDialogModel.setExposure(data.exposureText);
        exifDialogModel.setIso(data.isoText);
        exifDialogModel.setFnum(data.apertureText);
        exifDialogModel.setFocal(data.focalText);
        exifDialogModel.setFile_size(Formatter.formatFileSize(getApplication(), imageFile.getSize()));
        exifDialogModel.setRes_mp(data.megapixels);
        exifDialogModel.setDescription(data.description);
        exifDialogModel.setMiniText(data.caption(imageFile.getDisplayName()));
        exifDialogModel.notifyChange(); //important
    }

    public void invalidatePendingHistogram() {
        histogramGeneration++;
    }

    /**
     * Updates the {@link Histogram.HistogramModel} view which is associated with ExifDialogModel
     * check for more detail {@link com.particlesdevs.photoncamera.gallery.binding.CustomBinding#updateHistogram(Histogram, Histogram.HistogramModel)}
     */
    public void updateHistogramView(MediaFile imageFile) {
        // Keep the displayed bars until the selected image finishes analysis.
        final int generation = ++histogramGeneration;
        histogram().analyzeAsync(imageFile, model -> {
            if (generation != histogramGeneration) {
                return;
            }
            exifDialogModel.setHistogramModel(model);
        });
    }

    private Histogram histogram() {
        if (histogram == null) {
            histogram = new Histogram(getApplication(), null);
        }
        return histogram;
    }

    private String getDateText(String savedDate) {
        Date photoDate;
        try {
            photoDate = ParseExif.sFormatter.parse(savedDate); //parsing with the same formatter with which it was saved
        } catch (Exception ignored) {
            return "";
        }
        Locale locale = getApplication().getResources().getConfiguration().getLocales().get(0);
        String pattern = DateFormat.getBestDateTimePattern(locale, "EEEEdMMMy") + " \u2022 HH:mm:ss";
        return new SimpleDateFormat(pattern, locale).format(photoDate == null ? new Date() : photoDate);
    }

    @Override
    protected void onCleared() {
        super.onCleared();
        metadata.shutdownNow();
        exifGeneration++;
        histogramGeneration++;
        if (histogram != null) {
            histogram.close();
            histogram = null;
        }
    }

}
