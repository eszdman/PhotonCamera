package com.particlesdevs.photoncamera.processing.postpipeline;

import android.app.Application;
import android.content.Context;
import android.net.Uri;

import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelStore;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.files.MediaFile;
import com.particlesdevs.photoncamera.gallery.helper.GalleryRawReprocessor;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/** Optional end-to-end queue smoke test; outputs stay inside a private temporary directory. */
@RunWith(AndroidJUnit4.class)
public class RawBatchDeviceTest {
    private static MediaFile source(Path path, long id) {
        File file = path.toFile();
        return new ImageFile(id, Uri.fromFile(file), file.getName(), file.lastModified(),
                file.length(), file.getAbsolutePath());
    }

    @Test public void batchContinuesAfterFailureAndNeverOverwrites() throws Exception {
        String input = InstrumentationRegistry.getArguments().getString("reprocessInput");
        Assume.assumeNotNull(input);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        androidx.preference.PreferenceManager.setDefaultValues(context, R.xml.preferences, false);
        PreferenceKeys.setDefaults(context);
        Path directory = Files.createTempDirectory(context.getCacheDir().toPath(), "batch-test-");
        ViewModelStore store = new ViewModelStore();
        AtomicReference<GalleryRawReprocessor> model = new AtomicReference<>();
        AtomicReference<GalleryRawReprocessor.State> finished = new AtomicReference<>();
        CountDownLatch complete = new CountDownLatch(1);
        Observer<GalleryRawReprocessor.State> observer = state -> {
            if (!state.running && state.total > 0) {
                finished.set(state);
                complete.countDown();
            }
        };
        try {
            Path first = directory.resolve("first.dng");
            Path second = directory.resolve("second.dng");
            Path invalid = directory.resolve("invalid.dng");
            Files.copy(new File(input).toPath(), first);
            Files.copy(new File(input).toPath(), second);
            Files.write(invalid, new byte[]{0, 1, 2});
            Path existing = directory.resolve("first.jpg");
            Path existingHeic = directory.resolve("first.heic");
            Files.write(existing, new byte[]{42});
            Files.write(existingHeic, new byte[]{42});
            MediaFile a = source(first, 1), b = source(second, 2), bad = source(invalid, 3);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                GalleryRawReprocessor queue = new GalleryRawReprocessor((Application) context.getApplicationContext());
                model.set(queue);
                store.put("queue", queue);
                queue.getState().observeForever(observer);
                assertTrue(queue.start(Arrays.asList(bad, a, a, source(existing, 4), b)));
                assertFalse("An active batch must not be replaced", queue.start(Arrays.asList(a, b)));
            });
            assertTrue("Batch did not finish", complete.await(180, TimeUnit.SECONDS));
            GalleryRawReprocessor.State result = finished.get();
            assertEquals(3, result.total);
            assertEquals(3, result.completed);
            assertEquals(2, result.succeeded);
            assertEquals(1, result.failed);
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(existing));
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(existingHeic));
            Path firstOutput = directory.resolve(Files.exists(directory.resolve("first_1.heic"))
                    ? "first_1.heic" : "first_1.jpg");
            Path secondOutput = directory.resolve(Files.exists(directory.resolve("second.heic"))
                    ? "second.heic" : "second.jpg");
            assertTrue(Files.size(firstOutput) > 3);
            assertTrue(Files.size(secondOutput) > 3);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                assertTrue(result.consumeCompletion());
                assertFalse(result.consumeCompletion());
            });
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                if (model.get() != null) model.get().getState().removeObserver(observer);
                store.clear();
            });
            // Do not race a timed-out native render; keep that test directory for diagnosis.
            if (complete.getCount() == 0) {
                try (java.util.stream.Stream<Path> files = Files.list(directory)) {
                    for (Path file : (Iterable<Path>) files::iterator) Files.deleteIfExists(file);
                }
                Files.deleteIfExists(directory);
            }
        }
    }
}
