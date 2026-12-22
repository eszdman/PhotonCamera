package com.particlesdevs.photoncamera.gallery.helper;

import android.content.res.AssetFileDescriptor;
import android.os.ParcelFileDescriptor;

import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.io.DataInputStream;
import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.*;

public class GalleryCrawInputTest {
    private static AssetFileDescriptor asset(File file, long offset, long length) throws Exception {
        return new AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY),
                offset, length);
    }

    @Test public void directReplayNeedsWholeSeekableCrawAndDoesNotConsumeMagic() throws Exception {
        File cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        File input = File.createTempFile("direct-", ".craw", cache);
        try {
            Files.write(input.toPath(), new byte[]{'C','R','A','W','C','R','A','W'});
            try (AssetFileDescriptor full = asset(input, 0, AssetFileDescriptor.UNKNOWN_LENGTH);
                 AssetFileDescriptor prefix = asset(input, 0, 4);
                 AssetFileDescriptor suffix = asset(input, 4, 4)) {
                assertTrue(GalleryRawReprocessor.isSeekableCraw(full));
                assertFalse(GalleryRawReprocessor.isSeekableCraw(prefix));
                assertFalse(GalleryRawReprocessor.isSeekableCraw(suffix));
                try (DataInputStream in = new DataInputStream(full.createInputStream())) {
                    assertEquals(0x43524157, in.readInt());
                }
            }
            Files.write(input.toPath(), new byte[]{'P','K',3,4});
            try (AssetFileDescriptor zip = asset(input, 0, input.length())) {
                assertFalse(GalleryRawReprocessor.isSeekableCraw(zip));
            }
        } finally {
            Files.deleteIfExists(input.toPath());
        }
    }

    @Test public void pipeFallsBackWithoutReopeningOrLosingPrefix() throws Exception {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        try (AssetFileDescriptor asset = new AssetFileDescriptor(pipe[0], 0, AssetFileDescriptor.UNKNOWN_LENGTH)) {
            try (var out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                out.write(new byte[]{'C','R','A','W'});
            }
            assertFalse(GalleryRawReprocessor.isSeekableCraw(asset));
            try (DataInputStream in = new DataInputStream(asset.createInputStream())) {
                assertEquals(0x43524157, in.readInt());
                assertEquals(-1, in.read());
            }
        }
    }
}
