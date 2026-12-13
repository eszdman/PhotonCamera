package com.particlesdevs.photoncamera.gallery.helper;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.*;

public class ReprocessedJpegNameTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void keepsStemAndUsesRequestedSuffix() {
        assertEquals("IMG.123.jpg", ReprocessedJpegName.candidate("IMG.123.DNG", 0));
        assertEquals("IMG.123_1.jpg", ReprocessedJpegName.candidate("IMG.123.DNG", 1));
        assertEquals("IMG_12.jpg", ReprocessedJpegName.candidate("IMG.dng", 12));
        assertEquals("IMG_1.heic", ReprocessedJpegName.candidate("IMG.dng", 1, "heic"));
        assertEquals("IMG.jpg", ReprocessedJpegName.candidate("../IMG.dng", 0));
    }

    @Test public void neverOverwritesExistingFilesOrDirectories() throws Exception {
        Path directory = temporary.newFolder().toPath();
        Path original = directory.resolve("IMG.jpg");
        Files.write(original, new byte[]{42});
        Files.createDirectory(directory.resolve("IMG_1.jpg"));
        Path encoded = temporary.newFile("encoded.jpg").toPath();
        Files.write(encoded, new byte[]{1, 2, 3});
        Path result = ReprocessedJpegName.publish(encoded, directory, "IMG.dng");
        assertEquals("IMG_2.jpg", result.getFileName().toString());
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(original));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(result));
    }

    @Test public void usesActualEncoderExtensionIncludingJpegFallback() throws Exception {
        Path directory = temporary.newFolder().toPath();
        Path heic = temporary.newFile("render.heic").toPath();
        Path jpeg = temporary.newFile("fallback.jpg").toPath();
        assertEquals("IMG.heic", ReprocessedJpegName.publish(heic, directory, "IMG.dng").getFileName().toString());
        assertEquals("IMG_1.heic", ReprocessedJpegName.publish(heic, directory, "IMG.dng").getFileName().toString());
        assertEquals("IMG.jpg", ReprocessedJpegName.publish(jpeg, directory, "IMG.dng").getFileName().toString());
    }

    @Test public void mergedDngOnlyReservesANewDngWithoutAnImage() throws Exception {
        Path directory = temporary.newFolder().toPath();
        Path original = Files.write(directory.resolve("IMG.dng"), new byte[]{42});
        Path merged = Files.write(temporary.newFile("merged.dng").toPath(), new byte[]{7});
        Path result = ReprocessedJpegName.publish(merged, directory, "IMG.craw");
        assertEquals("IMG_1.dng", result.getFileName().toString());
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(original));
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(result));
        assertEquals(2, directory.toFile().list().length);
    }

    @Test public void failedCopyDoesNotLeaveAReservedFilename() throws Exception {
        Path directory = temporary.newFolder().toPath();
        Path missing = directory.resolve("missing.jpg");
        try {
            ReprocessedJpegName.publish(missing, directory, "RAW.dng");
            fail("Missing encoded input must fail");
        } catch (java.io.IOException expected) {
            assertFalse(Files.exists(directory.resolve("RAW.jpg")));
        }
    }

    @Test public void concurrentPublicationsReserveDifferentNames() throws Exception {
        Path directory = temporary.newFolder().toPath();
        Path encoded = temporary.newFile("render.jpg").toPath();
        Files.write(encoded, new byte[]{7});
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Path> first = pool.submit(() -> ReprocessedJpegName.publish(encoded, directory, "RAW.dng"));
            Future<Path> second = pool.submit(() -> ReprocessedJpegName.publish(encoded, directory, "RAW.dng"));
            Path a = first.get();
            Path b = second.get();
            assertNotEquals(a, b);
            assertTrue(Files.exists(directory.resolve("RAW.jpg")));
            assertTrue(Files.exists(directory.resolve("RAW_1.jpg")));
        } finally {
            pool.shutdownNow();
        }
    }
}
