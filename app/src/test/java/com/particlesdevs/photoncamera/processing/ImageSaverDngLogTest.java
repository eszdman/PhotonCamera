package com.particlesdevs.photoncamera.processing;

import com.particlesdevs.photoncamera.util.Log;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.*;

public class ImageSaverDngLogTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void createsMissingRawDirectoriesAndReusesThemForNextShot() throws IOException {
        Path dir = folder.getRoot().toPath().resolve("PhotonCamera/Raw");
        Path first = dir.resolve("first.dng");
        Path second = dir.resolve("second.dng");
        try (OutputStream output = ImageSaver.Util.openDngOutput(first)) {
            output.write(1);
        }
        try (OutputStream output = ImageSaver.Util.openDngOutput(second)) {
            output.write(2);
        }
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(first));
        assertArrayEquals(new byte[]{2}, Files.readAllBytes(second));
    }

    @Test public void failsWithoutReplacingFileBlockingRawDirectory() throws IOException {
        Path blocker = folder.newFile("Raw").toPath();
        Files.write(blocker, new byte[]{42});
        assertThrows(IOException.class, () -> ImageSaver.Util.openDngOutput(blocker.resolve("shot.dng")));
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(blocker));
    }

    @Test public void reportsMissingRawDirectoryWithOriginalException() {
        Path dir = folder.getRoot().toPath().resolve("Raw");
        Path file = dir.resolve("shot.dng");
        IOException failure = new IOException("open failed");
        try (MockedStatic<Log> log = mockStatic(Log.class)) {
            ImageSaver.Util.logDngFailure(file, failure);
            log.verify(() -> Log.e(eq("ImageSaver"), contains("path=" + file + " parent=" + dir
                    + " exists=false isDirectory=false readable=false writable=false"), same(failure)));
        }
    }

    @Test public void reportsAccessibleDirectoryAndPreservesWrappedWriteFailure() {
        Path dir = folder.getRoot().toPath();
        Path file = dir.resolve("shot.dng");
        RuntimeException failure = new RuntimeException("write failed", new IOException("no space"));
        try (MockedStatic<Log> log = mockStatic(Log.class)) {
            ImageSaver.Util.logDngFailure(file, failure);
            log.verify(() -> Log.e(eq("ImageSaver"), contains("path=" + file + " parent=" + dir
                    + " exists=true isDirectory=true readable=true writable=true usableBytes="), same(failure)));
        }
    }

    @Test public void rejectedDirectoryProbeDoesNotMaskSaveFailure() {
        Path file = mock(Path.class);
        when(file.toString()).thenReturn("/denied/shot.dng");
        when(file.toAbsolutePath()).thenThrow(new SecurityException("denied"));
        IOException failure = new IOException("open failed");
        try (MockedStatic<Log> log = mockStatic(Log.class)) {
            ImageSaver.Util.logDngFailure(file, failure);
            log.verify(() -> Log.e(eq("ImageSaver"), contains("path=/denied/shot.dng parent=unavailable"),
                    same(failure)));
        }
    }
}
