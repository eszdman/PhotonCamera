package com.particlesdevs.photoncamera.util;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32C;

import static org.junit.Assert.*;

public class CrawImportTest {
    @Test public void namesAreSafeAndDoNotAssumeStillBurst() {
        assertEquals("VID.123", CrawImport.stem("VID.123.CrAw"));
        assertEquals("IMG_1_burst", CrawImport.stem("IMG_1_burst.craw"));
        assertEquals("Imported", CrawImport.stem(".craw"));
        assertEquals("Imported", CrawImport.stem(null));
        assertEquals("Imported", CrawImport.stem("広".repeat(80) + ".craw"));
        assertEquals("_escape_file", CrawImport.stem("../escape\\file.craw"));
    }

    @Test public void shortReadsAndMultipleBuffersPreserveExactBytesWithoutThumbnail() throws Exception {
        byte[] original = archive("FRAM", 400013);
        var out = new ByteArrayOutputStream();
        CrawImport.copy(new ByteArrayInputStream(original) {
            @Override public int read(byte[] b, int off, int len) { return super.read(b, off, Math.min(len, 97)); }
            @Override public boolean markSupported() { return false; }
            @Override public void reset() { fail("Provider cannot seek"); }
        }, out);
        assertArrayEquals(original, out.toByteArray());
    }

    @Test public void rejectsWrongTypeMissingFrameCorruptionAndBadTrailer() {
        byte[] valid = archive("FRAM", 100);
        rejects(archive("AUDI", 100));
        rejects(archive("FRAM", 0));
        for (int i : new int[]{0, 6, 16, 20, 31, 32, 62, 80, valid.length - 21, valid.length - 16, valid.length - 1}) {
            byte[] bad = valid.clone();
            bad[i] ^= 0x40;
            rejects(bad);
        }
        for (int end = 0; end < valid.length; end++) rejects(Arrays.copyOf(valid, end));
        rejects(Arrays.copyOf(valid, valid.length + 1));
    }

    private static void rejects(byte[] bytes) {
        assertThrows(IOException.class, () -> CrawImport.copy(new ByteArrayInputStream(bytes), new ByteArrayOutputStream()));
    }

    private static byte[] archive(String tag, int payloadSize) {
        ByteBuffer data = ByteBuffer.allocate(payloadSize + 256).order(ByteOrder.LITTLE_ENDIAN);
        data.put("CRAW\0\0\2\0".getBytes(StandardCharsets.US_ASCII)).putLong(0);
        chunk(data, "META", new byte[]{'{', '}'});
        int frame = data.position();
        chunk(data, tag, new byte[payloadSize]);
        int index = data.position();
        chunk(data, "INDX", ByteBuffer.allocate(28).order(ByteOrder.LITTLE_ENDIAN).putInt(1)
                .put(tag.getBytes(StandardCharsets.US_ASCII)).putInt(0).putLong(frame).putLong(0).array());
        data.putLong(index).put("CRAWEND\0".getBytes(StandardCharsets.US_ASCII));
        return Arrays.copyOf(data.array(), data.position());
    }

    private static void chunk(ByteBuffer data, String tag, byte[] bytes) {
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, bytes.length);
        data.put(tag.getBytes(StandardCharsets.US_ASCII)).putInt(0).putLong(bytes.length)
                .put(bytes).putInt((int) crc.getValue());
    }
}
