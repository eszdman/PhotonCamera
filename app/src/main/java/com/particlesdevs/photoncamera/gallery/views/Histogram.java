package com.particlesdevs.photoncamera.gallery.views;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import com.particlesdevs.photoncamera.util.Log;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.request.FutureTarget;
import com.particlesdevs.photoncamera.gallery.files.MediaFile;
import com.particlesdevs.photoncamera.gallery.helper.CrawGlideModule;
import com.particlesdevs.photoncamera.processing.postpipeline.GalleryHistogram;

import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Gallery RGB histogram, computed on a dedicated worker and delivered on the main thread. */
public class Histogram extends View {
    private static final String TAG = "Histogram";
    private static final int HISTOGRAM_SIZE = 256;
    /** Longest decoded side. The histogram samples every third pixel on each axis. */
    private static final int SOURCE_SIZE = 800;

    private final Paint wallPaint;
    private final PorterDuffXfermode porterDuffXfermode = new PorterDuffXfermode(PorterDuff.Mode.ADD);
    private HistogramModel histogramModel;
    private final Path wallPath = new Path();
    private ExecutorService histogramExecutor;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean closed;

    float reinhard_extended(float v, float max_white){
        float numerator = v * (1.0f + (v / (max_white * max_white)));
        return numerator / (1.0f + v);
    }

    public Histogram(Context context, AttributeSet attributeSet) {
        super(context, attributeSet);
        wallPaint = new Paint();
    }

    /** Delivered on the main thread for a completed analysis. */
    public interface HistogramResultListener {
        void onHistogramReady(@Nullable HistogramModel model);
    }

    /**
     * Computes the histogram of a sampled image or cached CRAW preview on the
     * dedicated worker, then delivers the model on the main thread in request order.
     */
    public synchronized void analyzeAsync(@NonNull MediaFile file, @NonNull HistogramResultListener listener) {
        if (closed) return;
        if (histogramExecutor == null) {
            histogramExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "HistogramThread");
                thread.setPriority(Thread.MIN_PRIORITY);
                return thread;
            });
        }
        histogramExecutor.execute(() -> {
            HistogramModel model = null;
            Bitmap source = null;
            try {
                if (file.isBurstArchive()) {
                    if (!file.isZip()) model = analyzeCrawPreview(file);
                } else {
                    source = decodeSource(getContext().getContentResolver(), file.getFileUri(), SOURCE_SIZE);
                    if (source != null) model = buildModel(GalleryHistogram.compute(source, HISTOGRAM_SIZE));
                }
            } catch (Throwable t) {
                Log.d(TAG, "Histogram computation failed " + Log.getStackTraceString(t));
            } finally {
                if (source != null && !source.isRecycled()) {
                    try {
                        source.recycle();
                    } catch (Throwable ignored) {
                    }
                }
            }
            HistogramModel result = model;
            mainHandler.post(() -> {
                if (!closed) listener.onHistogramReady(result);
            });
        });
    }

    private HistogramModel analyzeCrawPreview(MediaFile file) throws Exception {
        // Hold our own Glide reference: the pager can recycle its view during analysis.
        RequestManager requests = Glide.with(getContext().getApplicationContext());
        FutureTarget<Bitmap> preview = CrawGlideModule.request(requests, file).submit();
        try {
            return buildModel(GalleryHistogram.compute(preview.get(), HISTOGRAM_SIZE));
        } finally {
            requests.clear(preview);
        }
    }

    public synchronized void close() {
        closed = true;
        if (histogramExecutor != null) histogramExecutor.shutdown();
    }

    @Nullable
    private Bitmap decodeSource(ContentResolver resolver, Uri uri, int maxSize) {
        Bitmap decoded = decodeWithBitmapFactory(resolver, uri, maxSize);
        if (decoded == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            decoded = decodeWithImageDecoder(resolver, uri, maxSize);
        }
        if (decoded == null || decoded.getConfig() == Bitmap.Config.ARGB_8888) return decoded;
        try {
            return decoded.copy(Bitmap.Config.ARGB_8888, false);
        } finally {
            decoded.recycle();
        }
    }

    /**
     * Sampled decode to {@code maxSize} on the longest side, in ARGB_8888:
     * the inSampleSize pass lands at or above the target, then an exact scale
     * brings it down to the size the histogram was tuned for.
     */
    @Nullable
    private Bitmap decodeWithBitmapFactory(ContentResolver resolver, Uri uri, int maxSize) {
        try (InputStream is = resolver.openInputStream(uri)) {
            if (is == null) return null;
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(is, null, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int max = Math.max(bounds.outWidth, bounds.outHeight);
            int sample = 1;
            while (max / (sample * 2) >= maxSize) sample *= 2;
            try (InputStream is2 = resolver.openInputStream(uri)) {
                if (is2 == null) return null;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap sampled = BitmapFactory.decodeStream(is2, null, opts);
                if (sampled == null) return null;
                int sampledMax = Math.max(sampled.getWidth(), sampled.getHeight());
                if (sampledMax <= maxSize || sampledMax <= 0) return sampled;
                float ratio = (float) maxSize / sampledMax;
                int width = Math.max(1, Math.round(sampled.getWidth() * ratio));
                int height = Math.max(1, Math.round(sampled.getHeight() * ratio));
                Bitmap scaled = Bitmap.createScaledBitmap(sampled, width, height, true);
                if (scaled != sampled) sampled.recycle();
                return scaled;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Fallback for sources BitmapFactory cannot open. */
    private Bitmap decodeWithImageDecoder(ContentResolver resolver, Uri uri, int maxSize) {
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(resolver, uri);
            return ImageDecoder.decodeBitmap(src, (decoder, info, source) -> {
                int w = info.getSize().getWidth();
                int h = info.getSize().getHeight();
                int max = Math.max(w, h);
                if (max > maxSize) {
                    float ratio = (float) maxSize / max;
                    decoder.setTargetSize(Math.max(1, Math.round(w * ratio)),
                            Math.max(1, Math.round(h * ratio)));
                }
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setUnpremultipliedRequired(false);
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
            });
        } catch (Throwable ignored) {
            return null;
        }
    }

    private HistogramModel buildModel(int[] bins) {
        int[][] colorsMap = new int[4][HISTOGRAM_SIZE];
        for (int channel = 0; channel < 3; channel++) {
            for (int i = 0; i < HISTOGRAM_SIZE; i++) {
                colorsMap[channel][i] = (int) Math.sqrt(bins[channel * HISTOGRAM_SIZE + i]);
            }
        }
        // Find max
        int maxY = 0;
        for (int i = 1; i < HISTOGRAM_SIZE - 1; i++) {
            int m = Math.max(colorsMap[0][i], Math.max(colorsMap[1][i], colorsMap[2][i]));
            maxY = Math.max(maxY, m);
        }
        int m0 = Math.max(colorsMap[0][0], Math.max(colorsMap[1][0], colorsMap[2][0]));
        int ms = Math.max(colorsMap[0][HISTOGRAM_SIZE - 1], Math.max(colorsMap[1][HISTOGRAM_SIZE - 1], colorsMap[2][HISTOGRAM_SIZE - 1]));
        if (maxY < Math.max(m0, ms)) {
            maxY = (maxY + Math.max(m0, ms)) / 2;
        }
        return new HistogramModel(HISTOGRAM_SIZE, colorsMap, maxY);
    }

    public void setHistogramModel(HistogramModel histogramModel) {
        this.histogramModel = histogramModel;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        //super.onDraw(canvas);
        int width = getWidth();
        int height = getHeight();

        wallPaint.setAntiAlias(true);
        wallPaint.setStyle(Paint.Style.STROKE);
        wallPaint.setARGB(100, 255, 255, 255);
        canvas.drawRect(0, 0, width, height, wallPaint);
        canvas.drawLine(width / 3.f, 0, width / 3.f, height, wallPaint);
        canvas.drawLine(2.f * width / 3.f, 0, 2.f * width / 3.f, height, wallPaint);

        if (histogramModel == null) return;

        float xInterval = ((float) getWidth() / ((float) histogramModel.getSize() + 1));
        for (int i = 0; i < 3; i++) {
            if (i == 0) {
                //wallpaint.setColor(0xFF0700);
                wallPaint.setARGB(0xFF, 0xFF, 0x07, 0x00);
            } else if (i == 1) {
                //wallpaint.setColor(0x1924B1);
                wallPaint.setARGB(0xFF, 0x00, 0xC9, 0x0D);
            } else {
                //wallpaint.setColor(0x00C90D);
                wallPaint.setARGB(0xFF, 0x19, 0x24, 0xB1);
            }
            wallPaint.setXfermode(porterDuffXfermode);
            wallPaint.setStyle(Paint.Style.FILL);
            wallPath.reset();
            wallPath.moveTo(0, height);
            for (int j = 0; j < histogramModel.getSize(); j++) {
                float value = (((float) histogramModel.getColorsMap()[i][j]) * ((float) (height) / histogramModel.getMaxY()));
                wallPath.lineTo(j * xInterval, height - value);
            }
            wallPath.lineTo(histogramModel.getSize() * xInterval, height);
            //wallPath.lineTo(histogramModel.getSize() * offset, height);
            canvas.drawPath(wallPath, wallPaint);
        }
    }

    /**
     * Simple data class that stores the data required to draw histogram
     */
    public static class HistogramModel {
        private final int size;
        private final int maxY;
        private final int[][] colorsMap;

        public HistogramModel(int size, int[][] colorsMap, int maxY) {
            this.size = size;
            this.maxY = maxY;
            this.colorsMap = colorsMap;
        }

        public int getSize() {
            return size;
        }

        public int getMaxY() {
            return maxY;
        }

        public int[][] getColorsMap() {
            return colorsMap;
        }

    }
}
