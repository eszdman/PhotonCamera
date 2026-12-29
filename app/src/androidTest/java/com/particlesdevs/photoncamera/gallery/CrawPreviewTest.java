package com.particlesdevs.photoncamera.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PointF;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.View;
import android.widget.FrameLayout;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestManager;
import com.bumptech.glide.request.FutureTarget;
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.adapters.ImageAdapter;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.helper.CrawGlideModule;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.views.CustomSSIV;
import com.particlesdevs.photoncamera.gallery.views.Histogram;
import com.particlesdevs.photoncamera.util.CrawWriter;

import org.junit.Test;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class CrawPreviewTest {
    @Test public void burstWritesToNonReopenableDescriptor() throws Exception {
        // A socketpair models a provider grant usable only through the descriptor.
        ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair();
        try (var input = new ParcelFileDescriptor.AutoCloseInputStream(pair[0])) {
            try (ParcelFileDescriptor output = pair[1]) {
                try (CrawWriter writer = CrawWriter.open(output, "{}", 0, 0)) {
                    ByteBuffer raw = ByteBuffer.allocateDirect(32 * 16 * 2);
                    writer.writeRaw16Frame(raw, 32, 16, 0, 0, "{}",
                            new CrawWriter.Preview(0, 1023, null, new float[]{1, 1, 1}, null), 10);
                    assertEquals(1, writer.frameCount());
                }
                assertTrue(output.getFileDescriptor().valid());
            }
            java.io.ByteArrayOutputStream archive = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = input.read(buffer)) != -1;) archive.write(buffer, 0, n);
            String bytes = archive.toString("ISO-8859-1");
            assertTrue(bytes.startsWith("CRAW"));
            assertTrue(bytes.indexOf("THMB") > 0);
            assertTrue(bytes.indexOf("FRAM") > bytes.indexOf("THMB"));
            ByteBuffer data = ByteBuffer.wrap(archive.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
            int payload = bytes.indexOf("FRAM") + 16;
            int picture = payload + 20 + data.getInt(payload + 16);
            assertEquals(3, data.get(picture));
            assertEquals(10, data.get(picture + 1));
            assertTrue(bytes.endsWith("CRAWEND\0"));
        }
    }

    @Test public void stillAndVideoUseSameUprightCachedPreview() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        RequestManager requests = Glide.with(context);
        ByteBuffer raw = ByteBuffer.allocateDirect(128 * 64 * 2).order(ByteOrder.nativeOrder());
        for (int y = 0; y < 64; ++y) for (int x = 0; x < 128; ++x)
            raw.putShort((short) ((x % 2 == 0 && y % 2 == 0) ? 1023 : 0));
        int[] still = null;
        for (boolean video : new boolean[]{false, true}) {
            File file = File.createTempFile("preview", ".craw", context.getCacheDir());
            try {
                CrawWriter.Preview preview = new CrawWriter.Preview(90, 1023, null, new float[]{1,1,1}, null);
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY);
                     CrawWriter writer = CrawWriter.open(fd, "{}", 0, 0)) {
                    if (video) {
                        ByteBuffer data = ByteBuffer.allocateDirect(65536);
                        int n = CrawWriter.encode(raw, 128, 64, 256, false, 0, 64, false, 0, 3, data, preview);
                        writer.writePreview(preview, 0);
                        writer.writeFrame(data, n, 0, "{}");
                    } else {
                        writer.writeShading(0, 1, 1, 1, new float[]{1,1,1,1});
                        writer.writeRaw16Frame(raw, 128, 64, 0, 0, "{}", preview);
                    }
                    assertEquals(1, writer.frameCount());
                }
                ImageFile model = new ImageFile(-1, Uri.fromFile(file), file.getName(), file.lastModified(),
                        file.length(), file.getPath());
                Bitmap bitmap = load(requests, model, false);
                assertEquals(32, bitmap.getWidth());
                assertEquals(64, bitmap.getHeight());
                // The selected tone settings can change even a saturated red.
                // Both writers must embed the same developed image.
                int[] pixels = new int[32 * 64];
                bitmap.getPixels(pixels, 0, 32, 0, 0, 32, 64);
                if (video) assertArrayEquals(still, pixels);
                else still = pixels;
                assertTrue(file.delete());
                // Glide notifies its target just before committing the disk entry.
                long deadline = SystemClock.elapsedRealtime() + 3000;
                while (true) {
                    try {
                        assertTrue(bitmap.sameAs(load(requests, model, true)));
                        break;
                    } catch (ExecutionException pending) {
                        if (SystemClock.elapsedRealtime() >= deadline) throw pending;
                        SystemClock.sleep(25);
                    }
                }
                ImageFile replaced = new ImageFile(-1, model.getFileUri(), file.getName(),
                        model.getLastModified() + 1, model.getSize(), file.getPath());
                try {
                    load(requests, replaced, true);
                    fail("Stale CRAW disk cache hit");
                } catch (ExecutionException expected) { /* Different revision. */ }
                // No source file remains: both consumers must use the preview cache.
                verifyViewer(context, requests, model, replaced);
            } finally {
                if (file.exists()) assertTrue(file.delete());
            }
        }
    }

    private static void verifyViewer(Context context, RequestManager requests, ImageFile file,
                                     ImageFile missing) throws Exception {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        var ready = new CompletableFuture<ImageAdapter.Holder>();
        var bars = new CompletableFuture<Histogram.HistogramModel>();
        var unavailable = new CompletableFuture<Histogram.HistogramModel>();
        ImageFile zip = new ImageFile(-2, file.getFileUri(), "old.zip", 0, 0, "");
        ImageAdapter adapter = new ImageAdapter(Arrays.asList(new GalleryItem(file), new GalleryItem(zip)));
        instrumentation.runOnMainSync(() -> {
            adapter.setImageLoader(context, requests);
            var holder = (ImageAdapter.Holder) adapter.onCreateViewHolder(new FrameLayout(context), adapter.getItemViewType(0));
            int size = View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY);
            holder.itemView.measure(size, size);
            holder.itemView.layout(0, 0, 960, 960);
            adapter.setImageEventListener(new SubsamplingScaleImageView.DefaultOnImageEventListener() {
                @Override public void onReady() { ready.complete(holder); }
            });
            adapter.onBindViewHolder(holder, 0);
            adapter.onViewAttachedToWindow(holder);
            Histogram histogram = new Histogram(context, null);
            histogram.analyzeAsync(file, bars::complete);
            histogram.analyzeAsync(missing, result -> {
                histogram.close();
                unavailable.complete(result);
            });
        });
        var holder = ready.get(5, TimeUnit.SECONDS);
        instrumentation.runOnMainSync(() -> {
            CustomSSIV view = holder.getSsiv();
            assertNotNull(view);
            assertSame(view, adapter.getActiveSsiv(0));
            assertEquals(15f, view.getScale(), 0.01f);
            view.setScaleAndCenter(30f, new PointF(16, 24));
            view.draw(new Canvas(Bitmap.createBitmap(960, 960, Bitmap.Config.ARGB_8888)));
            assertEquals(30f, view.getScale(), 0.01f);
            assertEquals(24f, view.getCenter().y, 0.01f);
            adapter.onViewDetachedFromWindow(holder);
            assertNull(adapter.getActiveSsiv(0));
            adapter.onViewAttachedToWindow(holder);
            assertSame(view, adapter.getActiveSsiv(0));
            adapter.onBindViewHolder(holder, 1);
            assertNull(holder.getSsiv());
            assertNull(adapter.getActiveSsiv(0));
            assertNull(view.getLoadingPreview());
            assertEquals(View.VISIBLE, holder.itemView.findViewById(R.id.archive_description).getVisibility());
            adapter.onViewDetachedFromWindow(holder);
            adapter.onViewRecycled(holder);
        });
        int[][] rgb = bars.get(5, TimeUnit.SECONDS).getColorsMap();
        assertTrue(rgb[0][255] > 0 && rgb[1][0] > 0 && rgb[2][0] > 0);
        assertEquals(0, rgb[0][0]);
        assertNull(unavailable.get(5, TimeUnit.SECONDS));
    }

    private static Bitmap load(RequestManager requests, ImageFile file, boolean diskOnly) throws Exception {
        FutureTarget<Bitmap> target = CrawGlideModule.request(requests, file)
                .skipMemoryCache(true).onlyRetrieveFromCache(diskOnly).submit();
        try {
            return target.get(5, TimeUnit.SECONDS).copy(Bitmap.Config.ARGB_8888, false);
        } finally {
            requests.clear(target);
        }
    }
}
