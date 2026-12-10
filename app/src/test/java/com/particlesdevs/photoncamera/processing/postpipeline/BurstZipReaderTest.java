package com.particlesdevs.photoncamera.processing.postpipeline;

import com.particlesdevs.photoncamera.util.BurstArchive;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;
import static org.junit.Assert.*;

public class BurstZipReaderTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void acceptsWriterOrderAndCleansScratchOnFailure() throws IOException {
        File zip = temp.newFile(), cache = temp.newFolder();
        BurstArchive.write(new FileOutputStream(zip), "still", 3, (i,out) -> out.write(i));
        List<Integer> seen = new ArrayList<>();
        BurstZipReader.read(zip, cache, f -> seen.add((int) Files.readAllBytes(f.toPath())[0]));
        assertEquals(Arrays.asList(0,1,2), seen);
        assertEquals(0, cache.list().length);
        try {
            BurstZipReader.read(zip, cache, f -> { throw new IOException("decode failed"); });
            fail();
        } catch (IOException expected) { assertEquals("decode failed",expected.getMessage()); }
        assertEquals(0, cache.list().length);
    }
    @Test public void rejectsUnexpectedMemberAndNeverExtractsItsName() throws IOException {
        File zip = temp.newFile(), cache = temp.newFolder();
        try (ZipOutputStream stream = new ZipOutputStream(new FileOutputStream(zip))) {
            stream.putNextEntry(new ZipEntry("../escaped.txt")); stream.write(1);
        }
        try {
            BurstZipReader.read(zip, cache, f -> fail()); fail();
        } catch (IOException expected) { assertNotNull(expected.getMessage()); }
        assertEquals(0, cache.list().length);
        assertFalse(new File(cache.getParentFile(),"escaped.txt").exists());
    }
}
