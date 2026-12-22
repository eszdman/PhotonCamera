package com.particlesdevs.photoncamera.processing.postpipeline;

import android.app.Application;
import android.content.Context;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import androidx.databinding.Observable;
import androidx.exifinterface.media.ExifInterface;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelStore;
import com.particlesdevs.photoncamera.api.ParseExif;
import androidx.preference.PreferenceManager;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.helper.GalleryRawReprocessor;
import com.particlesdevs.photoncamera.gallery.model.ExifDialogModel;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.viewmodel.ExifDialogViewModel;
import com.particlesdevs.photoncamera.processing.ProcessingXmp;
import com.particlesdevs.photoncamera.processing.encoder.HeicSupport;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.settings.HotPixelStore;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.settings.ReprocessOutput;
import com.particlesdevs.photoncamera.util.CrawWriter;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class CrawBurstReprocessorDeviceTest {
    @Test public void galleryPublishesMergedDngAndJpegWithHeicDisabled() throws Exception {
        checkGalleryOutputs(false, ReprocessOutput.IMAGE_DNG);
    }

    @Test public void galleryPublishesMergedDngAndHeicWhenEnabled() throws Exception {
        checkGalleryOutputs(true, ReprocessOutput.IMAGE_DNG);
    }

    @Test public void galleryPublishesOnlyImageWithCaptureExif() throws Exception {
        checkGalleryOutputs(false, ReprocessOutput.IMAGE);
    }

    @Test public void galleryPublishesOnlyMergedDng() throws Exception {
        checkGalleryOutputs(false, ReprocessOutput.DNG);
    }

    private static String description(ExifInterface exif) {
        byte[] value = exif.getAttributeBytes(ExifInterface.TAG_IMAGE_DESCRIPTION);
        assertNotNull("ImageDescription missing", value);
        return new String(value, StandardCharsets.UTF_8);
    }

    private static String xmp(ExifInterface exif) {
        byte[] value = exif.getAttributeBytes(ExifInterface.TAG_XMP);
        assertNotNull("XMP missing", value);
        return new String(value, StandardCharsets.UTF_8);
    }

    private static String descriptionField(String description, String key) {
        String prefix = key + "=";
        for (String line : description.split("\n")) {
            line = line.trim();
            if (line.startsWith(prefix)) {
                String value = line.substring(prefix.length());
                assertFalse("Empty " + key + " in ImageDescription", value.isEmpty());
                return value;
            }
        }
        throw new AssertionError("Missing " + prefix + " in ImageDescription: " + description);
    }

    private static long durationMs(String description, String key) {
        String value = descriptionField(description, key);
        assertTrue(key + " is not a nonnegative duration in milliseconds: " + value,
                value.matches("[0-9]+ms"));
        return Long.parseLong(value.substring(0, value.length() - 2));
    }

    private static void assertArchiveReadTiming(String xmp) {
        assertTrue("XMP must report archive reading separately from the merge",
                xmp.contains("photon:Stage=\"readArchive\""));
        assertFalse("Archive reading must not be reported as merge work",
                xmp.contains("photon:Group=\"VulkanMergeWallMs\" photon:Stage=\"readArchive\""));
    }

    private static void assertArchiveDetails(Context context, ImageFile archive) throws Exception {
        ViewModelStore store = new ViewModelStore();
        ExifDialogViewModel details = new ExifDialogViewModel((Application) context.getApplicationContext());
        ExifDialogModel model = details.getExifDataModel();
        CountDownLatch loaded = new CountDownLatch(1);
        Observable.OnPropertyChangedCallback observer = new Observable.OnPropertyChangedCallback() {
            @Override public void onPropertyChanged(Observable sender, int propertyId) {
                if (model.getDescription() != null) {
                    loaded.countDown();
                }
            }
        };
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                store.put("details", details);
                model.addOnPropertyChangedCallback(observer);
                details.updateModel(context.getContentResolver(), new GalleryItem(archive), null);
            });
            assertTrue("Archive details must show the stored description", loaded.await(5, TimeUnit.SECONDS));
            assertEquals("Original make Original camera", model.getDevice());
            assertEquals("ISO100", model.getIso());
            assertEquals("PhotonCamera burst input test", model.getDescription());
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                model.removeOnPropertyChangedCallback(observer);
                store.clear();
            });
        }
    }

    @Test public void rawLensUsesLowestMatchedExposureAndItsCalibration() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PreferenceManager.setDefaultValues(context, R.xml.preferences, false);
        PreferenceKeys.setDefaults(context);
        File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "rawlens-").toFile();
        File input = new File(dir, "IMG_20261216_105601_856_BURST.craw");
        File merged = new File(dir, "merged.dng");
        String meta = "{\"encoder\":\"RawLens-Burst\",\"extraData\":{\"recordingType\":\"BURST\"},"
                + "\"uniqueCameraModel\":\"Test camera\",\"width\":512,\"height\":384,\"sensorArrangment\":\"gbrg\","
                + "\"exifOrientation\":6,\"blackLevel\":[64,64,64,64],\"whiteLevel\":4095,"
                + "\"colorMatrix1\":[1,0,0,0,1,0,0,0,1]}";
        String frame = "{\"asShotNeutral\":[0.5,1,0.65],\"exposureTime\":891000,\"aperture\":1.7,\"iso\":";
        try {
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(input,
                    ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE);
                 CrawWriter writer = CrawWriter.open(fd, meta, 0, 0)) {
                ByteBuffer raw = ByteBuffer.allocateDirect(512 * 384 * 2).order(ByteOrder.nativeOrder());
                for (int i = 0; i < 512 * 384; i++) raw.putShort((short)(256 + i % 512));
                raw.rewind();
                writer.writeRaw16Frame(raw, 512, 384, 2, 0, "{\"metadataMatched\":false}");
                writer.writeRaw16Frame(raw, 512, 384, 2, 10000000, frame + "100,\"focalLengthMm\":4.1}");
                writer.writeRaw16Frame(raw, 512, 384, 2, 20000000, frame + "50,\"focalLengthMm\":6.06,"
                        + "\"lensShadingMapWidth\":2,\"lensShadingMapHeight\":2,"
                        + "\"lensShadingMap\":[[1.1,1,1,1],[1,1,1,1],[1,1,1,1],[1,1,1,1]]}");
            }
            BurstReprocessor.mergeToDng(input, dir, input.getName(), merged);
            ExifInterface exif = new ExifInterface(merged);
            assertEquals("2", descriptionField(description(exif), "FrameCount"));
            assertEquals("true", descriptionField(description(exif), "hasGainMap"));
            assertEquals(6, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, -1));
            ParseExif.ExifData capture = ParseExif.fromReprocessedDng(merged);
            assertEquals("Test camera", capture.MODEL);
            assertEquals("2026:12:16 10:56:01", capture.DATETIME);
            assertEquals("50", capture.PHOTOGRAPHIC_SENSITIVITY);
            assertEquals(6.06, android.util.Rational.parseRational(capture.FOCAL_LENGTH).doubleValue(), 1e-5);
            assertEquals(.000891, Double.parseDouble(capture.EXPOSURE_TIME), 1e-6);
        } finally {
            Files.deleteIfExists(merged.toPath());
            Files.deleteIfExists(input.toPath());
            Files.delete(dir.toPath());
        }
    }

    @Test public void cancelledDirectReplayKeepsBorrowedFdAndDeletesPartialDng() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        PreferenceManager.setDefaultValues(context, R.xml.preferences, false);
        PreferenceKeys.setDefaults(context);
        File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "cancel-replay-").toFile();
        File input = new File(dir, "input.craw");
        File merged = new File(dir, "merged.dng");
        try {
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(input,
                    ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE)) {
                writeVideo(fd, 512, 384, "archive-replay-camera", CrawWriter.CODEC_LIVE);
            }
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)) {
                AtomicReference<Thread> callback = new AtomicReference<>();
                try {
                    BurstReprocessor.replay(null, fd, dir, input.getName(), merged, false, (completed, total) -> {
                        callback.set(Thread.currentThread());
                        return false;
                    });
                    fail("Cancellation must abort the merge");
                } catch (IOException expected) {
                    assertSame(Thread.currentThread(), callback.get());
                }
                assertFalse(merged.exists());
                assertEquals(input.length(), fd.getStatSize());
            }
        } finally {
            Files.deleteIfExists(merged.toPath());
            Files.deleteIfExists(input.toPath());
            Files.delete(dir.toPath());
        }
    }

    @Test public void galleryMergesRaw10VideoWithAudioAndChangingExposure() throws Exception {
        String before = HotPixelStore.savedHotPixelSummary();
        assertEquals(0, HotPixelStore.snapshot(999999, 512, 384, 512, 384, 0, 0, 0, false).length);
        for (int codec : new int[]{1, CrawWriter.CODEC_LIVE, CrawWriter.CODEC_DENSE}) {
            checkGalleryOutputs(false, ReprocessOutput.IMAGE_DNG, codec);
            assertEquals(before, HotPixelStore.savedHotPixelSummary());
        }
    }

    private void checkGalleryOutputs(boolean requestHeic, ReprocessOutput output) throws Exception {
        checkGalleryOutputs(requestHeic, output, 0);
    }

    private static void writeVideo(ParcelFileDescriptor fd, int width, int height, String cameraId, int codec) throws Exception {
        String meta = "{\"generator\":\"PhotonCamera / CinematicRAWStudio-Encoder\","
                + "\"camera\":{\"make\":\"Original make\",\"model\":\"Original camera\",\"camera_id\":\"" + cameraId + "\"},"
                + "\"video\":{\"fps_num\":30,\"fps_den\":1,\"rotation\":90,\"codec\":" + codec + "},"
                + "\"sensor\":{\"width\":" + width + ",\"height\":" + height + ",\"cfa\":\"RGGB\",\"bit_depth\":10,"
                + "\"hot_pixels\":[[0,0],[10,10],[512,384]],\"black_level\":[64,64,64,64],\"white_level\":4095}}";
        String matched = "{\"metadata_matched\":true,\"exposure_ns\":10000000,\"aperture\":1.9,\"focal_length\":8.7,"
                + "\"awb_gains\":[2,1,1,1.5],\"ccm\":[[1,1],[0,1],[0,1],[0,1],[1,1],[0,1],[0,1],[0,1],[1,1]],"
                + "\"lshd_ref\":2,\"iso\":";
        try (CrawWriter writer = CrawWriter.open(fd, meta, 2, 48000)) {
            int stride = width / 4 * 5;
            ByteBuffer raw = ByteBuffer.allocateDirect(stride * height);
            ByteBuffer encoded = ByteBuffer.allocateDirect(width * height * 3);
            writer.writeAudio(new short[256], 0);
            writer.writeImu(1, new long[]{0}, new float[]{1,2,3});
            writer.writeShading(0, 1, 1, 1, new float[]{1,1,1,1});
            writer.writeShading(0, 2, 2, 2, new float[]{1.125f,1,1,1,1,1,1,1,1,1,1,1,1.125f,1,1,1});
            for (int i = 0; i < 3; i++) {
                raw.clear();
                for (int j = 0; j < width * height / 4; j++) {
                    int value = 4 + (20 + j % 32) * (i == 1 ? 2 : 1);
                    for (int k = 0; k < 4; k++) raw.put((byte) value);
                    raw.put((byte) 0);
                }
                int length = CrawWriter.encode(raw, width, height, stride, true, 0, height, false, 0, codec, encoded);
                assertEquals(codec, encoded.get(0));
                writer.writeFrame(encoded, length, i * 33333333L, i == 0 ? "{\"metadata_matched\":false}"
                        : matched + (i == 1 ? "200,\"hot_pixels\":[[10,10],[12,10]]}" : "100}"));
            }
        }
    }

    private void checkGalleryOutputs(boolean requestHeic, ReprocessOutput output, int videoCodec) throws Exception {
        boolean video = videoCodec != 0;
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var preferences = PreferenceManager.getDefaultSharedPreferences(context);
        String outputKey = context.getString(R.string.pref_gallery_reprocess_output);
        String oldOutput = preferences.getString(outputKey, null);
        String repairKey = "pref_tunable_esd4d_enablehotpixelcorrection";
        Integer oldRepair = preferences.contains(repairKey) ? preferences.getInt(repairKey, 0) : null;
        PreferenceManager.setDefaultValues(context, R.xml.preferences, false);
        PreferenceKeys.setDefaults(context);
        File dir = Files.createTempDirectory(context.getCacheDir().toPath(), "burst-test-").toFile();
        String stem = video ? "VID_20240102_030406_1" : "IMG_20240102_030405_burst";
        File input = new File(dir, stem + ".craw");
        File dng = new File(dir, stem + ".dng"), jpg = new File(dir, stem + ".jpg"), heic = new File(dir, stem + ".heic");
        boolean oldHeic = PreferenceKeys.isHeicSave();
        final int width = 512, height = 384;
        String identity = "[1,0,0,0,1,0,0,0,1]";
        String expectedDate = requestHeic ? "2024:01:02 03:04:05" : "2024:01:02 03:04:06";
        String cameraId = "archive-replay-camera";
        // Exercise both CRAW gain-map states even on devices that fall back to JPEG.
        boolean hasGainMap = requestHeic || video;
        String gainMap = hasGainMap ? ",\"gain_map_width\":2,\"gain_map_height\":2,"
                + "\"gain_map\":[1.125,1,1,1,1.125,1,1,1,1.125,1,1,1,1.125,1,1,1]" : "";
        String meta = "{\"photon_burst_version\":1,\"camera\":{\"make\":\"Original make\",\"model\":\"Original camera\","
                + "\"camera_id\":\"" + cameraId + "\"}," +
                (requestHeic ? "" : "\"capture_datetime\":\"" + expectedDate + "\",") +
                "\"image_description\":\"PhotonCamera burst input test\",\"xmp\":"
                + org.json.JSONObject.quote(ProcessingXmp.burstInputPacket("CRAW", 2)) + "," +
                "\"lens\":{\"apertures\":[1.899999976158142],\"focal_lengths\":[8.699999809265137]}," +
                "\"video\":{\"rotation\":90},\"sensor\":{" +
                "\"width\":" + width + ",\"height\":" + height + ",\"cfa\":\"RGGB\",\"bit_depth\":16," +
                "\"black_level\":[64,64,64,64],\"white_level\":4095,\"white_point\":[1,1,1]," +
                (requestHeic ? "\"sensor_to_intermediate\":" + identity + ",\"intermediate_to_srgb\":" + identity
                        : "\"illuminant1\":17,\"illuminant2\":21,\"color_matrix1\":" + identity + ",\"color_matrix2\":" + identity
                        + ",\"forward_matrix1\":" + identity + ",\"forward_matrix2\":" + identity) + gainMap + "}}";
        try {
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(input,
                    ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE)) {
                if (video) writeVideo(fd, width, height, cameraId, videoCodec);
                else try (CrawWriter writer = CrawWriter.open(fd, meta, 0, 0)) {
                    ByteBuffer raw = ByteBuffer.allocateDirect(width * height * 2).order(ByteOrder.nativeOrder());
                    for (int i = 0; i < width * height; i++) raw.putShort((short)(512 + (i % width) * 3));
                    raw.rewind();
                    for (int i = 0; i < 2; i++) writer.writeRaw16Frame(raw, width, height, 0,
                            i * 10000000L, "{\"iso\":100,\"exposure_ns\":10000000,\"layer_mpy\":1" +
                                    (requestHeic ? "}" : ",\"photon_merge_index\":" + (1 - i) + ",\"aperture\":1.9,\"focal_length\":8.7}"));
                }
            }
            Uri archiveUri = androidx.core.content.FileProvider.getUriForFile(context,
                    context.getPackageName() + ".provider", input);
            ImageFile archiveImage = new ImageFile(-1, archiveUri, input.getName(),
                    input.lastModified(), input.length(), input.getAbsolutePath());
            if (!video) assertArchiveDetails(context, archiveImage);
            if (video) preferences.edit().putInt(repairKey, 1).apply();
            PreferenceKeys.setHeicSave(requestHeic);
            // Exercise the initial default before the gallery settings screen has been opened.
            preferences.edit().putString(outputKey, output == ReprocessOutput.IMAGE_DNG ? null : output.value).apply();
            assertEquals(output, PreferenceKeys.getGalleryReprocessOutput());
            GalleryRawReprocessor queue = new GalleryRawReprocessor((Application) context.getApplicationContext());
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<GalleryRawReprocessor.State> result = new AtomicReference<>();
            AtomicReference<GalleryRawReprocessor.State> mergeProgress = new AtomicReference<>();
            Observer<GalleryRawReprocessor.State> observer = state -> {
                if (state.totalFrames > 0) mergeProgress.set(state);
                if (!state.running && state.completed == 1) { result.set(state); done.countDown(); }
            };
            try {
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
                    queue.getState().observeForever(observer);
                    queue.start(archiveImage);
                });
                assertTrue("Timed out waiting for burst outputs", done.await(120, TimeUnit.SECONDS));
                assertEquals(String.valueOf(result.get().failure), 1, result.get().succeeded);
                assertNotNull("Missing merge progress", mergeProgress.get());
                assertEquals(2, mergeProgress.get().totalFrames);
                assertEquals(2, mergeProgress.get().completedFrames);
                assertEquals(0, mergeProgress.get().completed); // Publication is a separate queue step.
                assertEquals(0, result.get().totalFrames);
            } finally {
                InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> queue.getState().removeObserver(observer));
            }
            assertTrue(input.isFile());
            assertEquals(output != ReprocessOutput.IMAGE, dng.isFile());
            if (output == ReprocessOutput.DNG) {
                assertFalse(jpg.exists());
                assertFalse(heic.exists());
                assertTrue(description(new ExifInterface(dng)).contains("PhotonCamera merged burst"));
                return;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            boolean expectHeic = requestHeic && HeicSupport.isHeicEncodeSupported();
            File photo = expectHeic ? heic : jpg;
            assertTrue("Missing " + photo.getName(), photo.isFile());
            assertFalse("Unexpected extra companion", (expectHeic ? jpg : heic).exists());
            BitmapFactory.decodeFile(photo.getPath(), bounds);
            if (expectHeic) {
                assertTrue("Not a HEIC image: " + bounds.outMimeType,
                        "image/heic".equals(bounds.outMimeType) || "image/heif".equals(bounds.outMimeType));
            } else {
                assertEquals("image/jpeg", bounds.outMimeType);
            }
            // TinyDNG currently writes capture tags in IFD0; the gallery must still propagate them
            // into a standard EXIF IFD in both JPEG and HEIC companions.
            ExifInterface savedExif = new ExifInterface(photo);
            assertEquals("Original make", savedExif.getAttribute(ExifInterface.TAG_MAKE));
            assertEquals("Original camera", savedExif.getAttribute(ExifInterface.TAG_MODEL));
            assertEquals(expectedDate, savedExif.getAttribute(ExifInterface.TAG_DATETIME));
            assertEquals(expectedDate, savedExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL));
            assertEquals(1.9, savedExif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, -1), 1e-9);
            assertEquals(8.7, savedExif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, -1), 1e-9);
            assertEquals(100, savedExif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, -1));
            assertEquals(0.01, savedExif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, -1), 1e-6);
            assertEquals(bounds.outWidth, savedExif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, -1));
            assertEquals(bounds.outHeight, savedExif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, -1));
            assertEquals(ExifInterface.ORIENTATION_NORMAL,
                    savedExif.getAttributeInt(ExifInterface.TAG_ORIENTATION, -1));
            if (output == ReprocessOutput.IMAGE) return;
            ParseExif.ExifData capture = ParseExif.fromReprocessedDng(dng);
            assertEquals("100", capture.PHOTOGRAPHIC_SENSITIVITY);
            assertEquals(0.01, Double.parseDouble(capture.EXPOSURE_TIME), 1e-6);
            ExifInterface merged = new ExifInterface(dng);
            String photoDescription = description(savedExif);
            String mergedDescription = description(merged);
            assertTrue(mergedDescription.contains("PhotonCamera merged burst"));
            assertEquals("CRAW", descriptionField(photoDescription, "ReplaySource"));
            assertEquals("2", descriptionField(photoDescription, "FrameCount"));
            assertEquals(cameraId, descriptionField(photoDescription, "CameraID"));
            assertEquals(Boolean.toString(hasGainMap), descriptionField(photoDescription, "hasGainMap"));
            for (String key : new String[]{"ReplaySource", "FrameCount", "CameraID", "hasGainMap", "DenoiseOn",
                    "Sharp", "Sat", "Contrast", "ExpoCorrect", "Denoise", "Noise Merging", "Shadows",
                    "Compressor", "Color", "PreviewFormat", "FocalL"}) {
                assertEquals(key + " differs across the companion pair", descriptionField(photoDescription, key),
                        descriptionField(mergedDescription, key));
            }
            long mergeMs = durationMs(mergedDescription, "MergeTime");
            assertTrue("Merged RAW must report the actual merge time", mergeMs > 0);
            assertEquals("Both descriptions must report the same merge", mergeMs,
                    durationMs(photoDescription, "MergeTime"));
            assertEquals("Merged RAW has no post-processing time", 0L,
                    durationMs(mergedDescription, "PostProcessingTime"));
            long mergedPrepareMs = durationMs(mergedDescription, "PrepareRawTime");
            long photoPrepareMs = durationMs(photoDescription, "PrepareRawTime");
            long postMs = durationMs(photoDescription, "PostProcessingTime");
            assertTrue("Merged RAW total must cover preparation and merge",
                    durationMs(mergedDescription, "TotalProcessingTime") >= mergedPrepareMs + mergeMs);
            assertTrue("Rendered total must cover preparation, merge and post-processing",
                    durationMs(photoDescription, "TotalProcessingTime") >= photoPrepareMs + mergeMs + postMs);
            assertFalse(photoDescription.contains("VulkanMergeWallMs"));
            assertFalse(photoDescription.contains("<rdf:"));
            String photoXmp = xmp(savedExif);
            String mergedXmp = xmp(merged);
            assertTrue(photoXmp.contains("VulkanMergeWallMs"));
            assertTrue(photoXmp.contains("VulkanPostWallMs"));
            assertFalse(photoXmp.contains("photon:Group=\"ReplayWallMs\" photon:Stage=\"rawInput\""));
            assertTrue(mergedXmp.contains("VulkanMergeWallMs"));
            assertFalse("Merged RAW has not been through the post pipeline", mergedXmp.contains("VulkanPostWallMs"));
            assertArchiveReadTiming(photoXmp);
            assertArchiveReadTiming(mergedXmp);
            for (String packet : new String[]{photoXmp, mergedXmp}) {
                assertTrue(packet.contains("photon:Group=\"CrawInputWallMs\" photon:Stage=\"readFrameBytes\""));
                assertTrue(packet.contains("photon:Group=\"CrawInputWallMs\" photon:Stage=\"verifyFrameChunks\""));
                assertTrue(packet.contains("photon:Group=\"CrawInputWallMs\" photon:Stage=\"decodeFrames\""));
                assertTrue(packet.contains("photon:Group=\"CrawDecodeFrameMs\" photon:Stage=\"average\""));
                assertTrue(packet.contains("photon:Group=\"CrawDecodeFrameMs\" photon:Stage=\"max\""));
            }
            try (NativeFrame rendered = DngReprocessor.render(dng)) {
                assertEquals(bounds.outWidth, rendered.width());
                assertEquals(bounds.outHeight, rendered.height());
            }
        } finally {
            if (video) {
                if (oldRepair == null) preferences.edit().remove(repairKey).apply();
                else preferences.edit().putInt(repairKey, oldRepair).apply();
            }
            preferences.edit().putString(outputKey, oldOutput).apply();
            PreferenceKeys.setHeicSave(oldHeic);
            Files.deleteIfExists(dng.toPath());
            Files.deleteIfExists(jpg.toPath());
            Files.deleteIfExists(heic.toPath());
            Files.deleteIfExists(input.toPath());
            Files.delete(dir.toPath());
        }
    }
}
