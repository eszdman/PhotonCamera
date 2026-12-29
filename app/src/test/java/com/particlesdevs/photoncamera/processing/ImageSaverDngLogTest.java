package com.particlesdevs.photoncamera.processing;

import com.particlesdevs.photoncamera.util.Log;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.nio.file.Path;

import static org.mockito.Mockito.*;

public class ImageSaverDngLogTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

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
