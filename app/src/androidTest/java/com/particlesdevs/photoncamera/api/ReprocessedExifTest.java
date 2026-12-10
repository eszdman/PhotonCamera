package com.particlesdevs.photoncamera.api;

import android.graphics.Bitmap;
import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.*;

/** Fast metadata regression: no camera, Vulkan pipeline, archive decoding or encoder required. */
@RunWith(AndroidJUnit4.class)
public class ReprocessedExifTest {
    private static void entry(ByteBuffer b, int tag, int type, int count, int value) {
        b.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }

    @Test public void oldMergedDngRecoversMissingMetadataWithoutReplacingMergedExposure() throws Exception {
        File cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        Path directory = Files.createTempDirectory(cache.toPath(), "legacy-burst-exif-");
        Path original = directory.resolve("IMG_20261210_155024.dng");
        // A content URI is staged under a generic name; lookup must use the source display name.
        Path staged = directory.resolve("input.dng");
        String mergedName = "IMG_20261210_155024_burst_1.dng";
        try {
            ByteBuffer b = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
            b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) 6);
            entry(b, 271, 2, 7, 128);
            entry(b, 272, 2, 7, 136);
            entry(b, 306, 2, 20, 144);
            entry(b, 33437, 5, 1, 168);
            entry(b, 34855, 3, 1, 272);
            entry(b, 37386, 5, 1, 176);
            b.putInt(0).position(128);
            b.put("Xiaomi\0".getBytes(StandardCharsets.US_ASCII)).position(136);
            b.put("Camera\0".getBytes(StandardCharsets.US_ASCII)).position(144);
            b.put("2026:12:10 15:50:27\0".getBytes(StandardCharsets.US_ASCII)).position(168);
            b.putInt(19).putInt(10).putInt(87).putInt(10);
            Files.write(original, b.array());

            b = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
            b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) 3);
            byte[] marker = "PhotonCamera merged burst\0".getBytes(StandardCharsets.US_ASCII);
            entry(b, 270, 2, marker.length, 128);
            entry(b, 33434, 5, 1, 160);
            entry(b, 34855, 3, 1, 1129);
            b.putInt(0).position(128);
            b.put(marker).position(160);
            b.putInt(1).putInt(104);
            Files.write(staged, b.array());

            ParseExif.ExifData recovered = ParseExif.fromReprocessedDng(staged.toFile(), mergedName, directory.toFile());
            assertEquals("Xiaomi", recovered.MAKE);
            assertEquals("Camera", recovered.MODEL);
            assertEquals("1.9", recovered.F_NUMBER);
            assertEquals("87/10", recovered.FOCAL_LENGTH);
            assertEquals("2026:12:10 15:50:27", recovered.DATETIME_ORIGINAL);
            assertEquals("1129", recovered.PHOTOGRAPHIC_SENSITIVITY);
            assertEquals(1d / 104, Double.parseDouble(recovered.EXPOSURE_TIME), 1e-9);

            ParseExif.ExifData withoutOriginal = ParseExif.fromReprocessedDng(staged.toFile(), mergedName, null);
            assertEquals("2026:12:10 15:50:24", withoutOriginal.DATETIME_ORIGINAL);
            assertNull(withoutOriginal.MODEL);
            b.put(128, (byte) 'x'); // A similar filename alone must not borrow metadata.
            Files.write(staged, b.array());
            assertNull(ParseExif.fromReprocessedDng(staged.toFile(), mergedName, directory.toFile()).MODEL);
        } finally {
            Files.deleteIfExists(staged);
            Files.deleteIfExists(original);
            Files.delete(directory);
        }
    }

    @Test public void tinyDngIfd0CaptureTagsBecomeStandardRenderedExif() throws Exception {
        File dir = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        File dng = File.createTempFile("capture-ifd0-", ".dng", dir);
        File jpeg = File.createTempFile("capture-rendered-", ".jpg", dir);
        try {
            ByteBuffer b = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
            b.put((byte) 'I').put((byte) 'I').putShort((short) 42).putInt(8).putShort((short) 6);
            entry(b, 34855, 3, 1, 640);
            entry(b, 33434, 5, 1, 128);
            entry(b, 33437, 5, 1, 136);
            entry(b, 37386, 5, 1, 144);
            entry(b, 274, 3, 1, 6);
            entry(b, 256, 4, 1, 8192);
            b.putInt(0).position(128);
            b.putInt(1).putInt(125).putInt(1_899_999).putInt(1_000_000)
                    .putInt(8_699_999).putInt(1_000_000);
            Files.write(dng.toPath(), b.array());
            ParseExif.ExifData data = ParseExif.fromReprocessedDng(dng);
            assertEquals("640", data.PHOTOGRAPHIC_SENSITIVITY);
            assertEquals(0.008, Double.parseDouble(data.EXPOSURE_TIME), 1e-9);
            assertNull("Do not claim replay device captured the RAW", data.MODEL);
            assertNull(data.IMAGE_WIDTH);
            assertNull(data.DATETIME);
            data.setRenderedSize(32, 24);
            assertNotNull("Inline APP1 path must also carry capture metadata", ParseExif.buildApp1Segment(data));
            Bitmap bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888);
            try (FileOutputStream stream = new FileOutputStream(jpeg)) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream));
            } finally { bitmap.recycle(); }
            ParseExif.setJpegAttributes(jpeg, data).saveAttributes();
            ExifInterface saved = new ExifInterface(jpeg);
            assertEquals(640, saved.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, -1));
            assertEquals(0.008, saved.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1), 1e-9);
            assertEquals(1.9, saved.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1), 1e-9);
            assertEquals(8.7, saved.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1), 1e-9);
            assertEquals(32, saved.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, -1));
            assertEquals(24, saved.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, -1));
            assertEquals(ExifInterface.ORIENTATION_NORMAL, saved.getAttributeInt(ExifInterface.TAG_ORIENTATION, -1));
            assertEquals(1, saved.getAttributeInt(ExifInterface.TAG_COLOR_SPACE, -1));
            assertNull("JPEG quality must not be written as a compression code", saved.getAttribute(ExifInterface.TAG_COMPRESSION));
        } finally {
            Files.deleteIfExists(dng.toPath());
            Files.deleteIfExists(jpeg.toPath());
        }
    }
}
