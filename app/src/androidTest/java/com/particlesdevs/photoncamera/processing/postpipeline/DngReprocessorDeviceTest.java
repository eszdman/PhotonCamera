package com.particlesdevs.photoncamera.processing.postpipeline;

import android.content.Context;
import android.graphics.BitmapFactory;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.processing.encoder.StillEncoder;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.*;

/** Optional real-DNG smoke test: supply -e reprocessInput /absolute/path/to/input.dng. */
@RunWith(AndroidJUnit4.class)
public class DngReprocessorDeviceTest {
    @Test public void rejectsInvalidDng() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File input = File.createTempFile("invalid-dng-", ".dng", context.getCacheDir());
        try {
            Files.write(input.toPath(), new byte[]{0, 1, 2, 3});
            try (NativeFrame ignored = DngReprocessor.render(input)) {
                fail("Invalid DNG must not render");
            } catch (IOException expected) {
                assertNotNull(expected.getMessage());
            }
        } finally {
            assertTrue(input.delete());
        }
    }

    @Test public void rendersDngAndEncodesJpeg() throws Exception {
        String path = InstrumentationRegistry.getArguments().getString("reprocessInput");
        Assume.assumeNotNull(path);
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        // Instrumentation starts Application directly, bypassing CameraActivity's preference setup.
        androidx.preference.PreferenceManager.setDefaultValues(context,
                com.particlesdevs.photoncamera.R.xml.preferences, false);
        com.particlesdevs.photoncamera.settings.PreferenceKeys.setDefaults(context);
        File output = File.createTempFile("reprocess-test-", ".jpg", context.getCacheDir());
        try (NativeFrame frame = DngReprocessor.render(new File(path))) {
            assertTrue(frame.width() > 0);
            assertTrue(frame.height() > 0);
            StillEncoder.Result result = StillEncoder.encodeStill(output.toPath(), frame, null, false);
            assertTrue("JPEG encoding failed", result.saved);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(output.getAbsolutePath(), options);
            assertEquals(frame.width(), options.outWidth);
            assertEquals(frame.height(), options.outHeight);
            assertTrue(output.length() > 0);
            String preview = InstrumentationRegistry.getArguments().getString("reprocessPreview");
            if (preview != null) {
                // Optional test artifact stays in app-private storage, never in the user's gallery.
                Files.copy(output.toPath(), new File(context.getCacheDir(), new File(preview).getName()).toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            assertTrue(output.delete());
        }
    }
}
