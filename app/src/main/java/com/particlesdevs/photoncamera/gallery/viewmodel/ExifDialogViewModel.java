package com.particlesdevs.photoncamera.gallery.viewmodel;


import android.annotation.SuppressLint;
import android.app.Application;
import android.content.ContentResolver;
import android.graphics.Point;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.util.LruCache;

import androidx.annotation.Nullable;
import androidx.lifecycle.AndroidViewModel;

import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.files.MediaFile;
import com.particlesdevs.photoncamera.gallery.model.ExifDialogModel;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.views.Histogram;

import org.apache.commons.io.FileUtils;

import java.text.SimpleDateFormat;
import java.util.Date;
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
    /** Single histogram computer for this ViewModel; owns its GL context. */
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
        if (file.isBurstArchive()) exifDialogModel.setHistogramModel(null);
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
        cancelPendingMetadata();
        final int generation = exifGeneration;
        GalleryExif cached = cache.get(item);
        if (cached != null) {
            applyExifData(item.getFile(), cached);
            return;
        }
        pendingMetadata = metadata.submit(() -> {
            GalleryExif data = load(contentResolver, item, knownDimensions);
            mainHandler.post(() -> {
                if (generation != exifGeneration) return;
                applyExifData(item.getFile(), data);
            });
        });
    }

    private GalleryExif load(ContentResolver resolver, GalleryItem item, @Nullable Point dimensions) {
        LruCache<GalleryItem, GalleryExif> currentCache = cache;
        GalleryExif data = currentCache.get(item);
        if (data == null) {
            MediaFile file = item.getFile();
            data = file.isBurstArchive() ? GalleryExif.readArchive(resolver, file.getFileUri(), file.getDisplayName())
                    : GalleryExif.read(resolver, file.getFileUri(), dimensions);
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
        long size = imageFile.getSize();
        exifDialogModel.setFile_size(size > Integer.MAX_VALUE ? Formatter.formatFileSize(getApplication(), size)
                : FileUtils.byteCountToDisplaySize((int) size));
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
    public void updateHistogramView(ImageFile imageFile) {
        // Keep the displayed bars until the selected image finishes analysis.
        final int generation = ++histogramGeneration;
        histogram().analyzeAsync(getApplication().getContentResolver(), imageFile.getFileUri(), model -> {
            if (generation != histogramGeneration) {
                return;
            }
            exifDialogModel.setHistogramModel(model);
        });
    }

    /**
     * The histogram computer is reused for the ViewModel's lifetime so its GL
     * context is created (and later destroyed) exactly once, instead of once
     * per image.
     */
    private Histogram histogram() {
        if (histogram == null) {
            histogram = new Histogram(getApplication(), null);
        }
        return histogram;
    }

    private String getDateText(String savedDate) {
        @SuppressLint("SimpleDateFormat")
        SimpleDateFormat displayedDateFormat = new SimpleDateFormat("EEEE, dd MMM, yyyy \u2022 HH:mm:ss");
        Date photoDate;
        try {
            photoDate = ParseExif.sFormatter.parse(savedDate); //parsing with the same formatter with which it was saved
        } catch (Exception ignored) {
            return "";
        }
        return displayedDateFormat.format(photoDate == null ? new Date() : photoDate);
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
