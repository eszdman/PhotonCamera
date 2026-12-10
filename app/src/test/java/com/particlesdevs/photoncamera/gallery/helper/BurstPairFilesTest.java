package com.particlesdevs.photoncamera.gallery.helper;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.*;

public class BurstPairFilesTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void eitherExtensionReservesTheWholeStem() throws Exception {
        checkCollisions(".jpg");
        checkCollisions(".heic");
    }

    private void checkCollisions(String extension) throws Exception {
        Path dir = temporary.newFolder().toPath();
        Files.write(dir.resolve("shot" + extension), new byte[]{3});
        Files.write(dir.resolve("shot_1.dng"), new byte[]{4});
        Path dng = Files.write(temporary.newFile().toPath(), new byte[]{1});
        Path photo = Files.write(temporary.newFile("encoded" + extension).toPath(), new byte[]{2});

        BurstPairFiles pair = BurstPairFiles.publish(dir, dng, photo, "../shot.craw");
        assertEquals("shot_2.dng", pair.dng);
        assertEquals("shot_2.dng + shot_2" + extension, pair.description());
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(dir.resolve(pair.dng)));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(dir.resolve("shot_2" + extension)));
        assertArrayEquals(new byte[]{3}, Files.readAllBytes(dir.resolve("shot" + extension)));
        assertArrayEquals(new byte[]{4}, Files.readAllBytes(dir.resolve("shot_1.dng")));
        assertFalse(Files.exists(dir.resolve("shot.dng")));
        assertFalse(Files.exists(dir.resolve("shot_1" + extension)));
    }

    @Test public void failedSecondCopyRollsBackBothNamesAndPreservesSources() throws Exception {
        Path dir = temporary.newFolder().toPath();
        Path staged = Files.write(temporary.newFile().toPath(), new byte[]{42});
        try {
            BurstPairFiles.publish(dir, staged, dir.resolve("missing.jpg"), "shot.zip");
            fail("Missing second input should fail");
        } catch (IOException expected) {
            assertArrayEquals(new String[0], dir.toFile().list());
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(staged));
        }
    }

    @Test public void concurrentPublishersDoNotSplitOrOverwritePairs() throws Exception {
        Path dir = temporary.newFolder().toPath();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<BurstPairFiles> first = pool.submit(publication(dir, (byte) 1));
            Future<BurstPairFiles> second = pool.submit(publication(dir, (byte) 2));
            BurstPairFiles a = first.get(), b = second.get();
            assertNotEquals(a.dng, b.dng);
            assertArrayEquals(new byte[]{1}, Files.readAllBytes(dir.resolve(a.dng)));
            assertArrayEquals(new byte[]{1}, Files.readAllBytes(dir.resolve(a.photo)));
            assertArrayEquals(new byte[]{2}, Files.readAllBytes(dir.resolve(b.dng)));
            assertArrayEquals(new byte[]{2}, Files.readAllBytes(dir.resolve(b.photo)));
        } finally { pool.shutdownNow(); }
    }

    private Callable<BurstPairFiles> publication(Path dir, byte marker) throws IOException {
        Path input = Files.write(temporary.newFile("source" + marker + ".jpg").toPath(), new byte[]{marker});
        return () -> BurstPairFiles.publish(dir, input, input, "same.craw");
    }
}
