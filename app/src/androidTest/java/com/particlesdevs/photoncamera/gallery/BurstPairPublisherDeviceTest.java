package com.particlesdevs.photoncamera.gallery;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.filters.SdkSuppress;

import com.particlesdevs.photoncamera.gallery.helper.BurstPairPublisher;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.*;

@SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
public class BurstPairPublisherDeviceTest {
    /** Query only the exact UUID-based names created by this test, including unfinished rows. */
    private static Map<String, Uri> rows(ContentResolver r, String stem) {
        Uri collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String[] names = {stem + ".dng", stem + ".jpg", stem + "_1.dng", stem + "_1.jpg",
                stem + "_2.dng", stem + "_2.jpg", stem + ".heic", stem + "_1.heic", stem + "_2.heic"};
        Map<String, Uri> matches = new HashMap<>();
        try (Cursor cursor = r.query(MediaStore.setIncludePending(collection),
                new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME},
                MediaStore.MediaColumns.DISPLAY_NAME + " IN (?,?,?,?,?,?,?,?,?)", names, null)) {
            assertNotNull(cursor);
            while (cursor.moveToNext()) matches.put(cursor.getString(1), ContentUris.withAppendedId(collection, cursor.getLong(0)));
        }
        return matches;
    }

    @Test public void mediaStoreAllocatesPairAndRollsBackBothPendingRowsOnFailure() throws Exception {
        Context c = ApplicationProvider.getApplicationContext();
        ContentResolver resolver = c.getContentResolver();
        String stem = "photon-test-" + UUID.randomUUID();
        Path input = Files.createTempFile(c.getCacheDir().toPath(), "pair-", ".jpg");
        Path heic = Files.createTempFile(c.getCacheDir().toPath(), "pair-", ".heic");
        try {
            Files.write(heic, new byte[]{0,0,0,20,102,116,121,112,104,101,105,99,0,0,0,0,104,101,105,99});
            Files.write(input, new byte[]{1,2,3});
            String source = stem + ".craw";
            assertEquals(stem + ".dng + " + stem + ".jpg", BurstPairPublisher.publish(c, input, input, null, source));
            assertEquals(stem + "_1.dng + " + stem + "_1.heic", BurstPairPublisher.publish(c, input, heic, null, source));
            Map<String, Uri> before = rows(resolver, stem);
            assertEquals(4, before.size());
            assertEquals("image/heic", resolver.getType(before.get(stem + "_1.heic")));
            try {
                BurstPairPublisher.publish(c, input, input.resolveSibling(stem + "-missing.heic"), null, source);
                fail("Expected second copy to fail");
            } catch (IOException expected) {
                assertEquals(before, rows(resolver, stem));
            }
        } finally {
            for (Uri item : rows(resolver, stem).values()) resolver.delete(item, null, null);
            Files.deleteIfExists(heic);
            Files.deleteIfExists(input);
        }
    }
}
