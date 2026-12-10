package com.particlesdevs.photoncamera.api;

import org.junit.Test;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import static org.junit.Assert.*;

public class DngCaptureMetadataTest {
    private static ByteBuffer fixture(ByteOrder order, boolean subIfd) {
        ByteBuffer b = ByteBuffer.allocate(256).order(order);
        b.put((byte) (order == ByteOrder.LITTLE_ENDIAN ? 'I' : 'M'));
        b.put(b.get(0)).putShort((short) 42).putInt(8);
        if (subIfd) {
            b.putShort((short) 1);
            entry(b, 34665, 4, 1, 32);
            b.putInt(0).position(32);
        }
        b.putShort((short) 6);
        entry(b, 34855, 3, 1, order == ByteOrder.LITTLE_ENDIAN ? 640 : 640 << 16);
        entry(b, 33434, 5, 1, 160);
        entry(b, 33437, 5, 1, 168);
        entry(b, 37386, 5, 1, 176);
        entry(b, 274, 3, 1, 6); // Never copy RAW rotation.
        entry(b, 256, 4, 1, 8192); // Never copy RAW dimensions.
        b.putInt(0).position(160);
        b.putInt(1).putInt(125).putInt(18).putInt(10).putInt(475).putInt(100);
        return b;
    }

    private static void entry(ByteBuffer b, int tag, int type, int count, int value) {
        b.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }

    private static Map<String, String> read(byte[] bytes) throws IOException {
        Path path = Files.createTempFile("dng-capture-", ".dng");
        try {
            Files.write(path, bytes);
            return DngCaptureMetadata.read(path.toFile());
        } finally { Files.delete(path); }
    }

    @Test public void readsTinyDngIfd0CaptureTagsInBothByteOrders() throws Exception {
        for (ByteOrder order : new ByteOrder[]{ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN}) {
            Map<String, String> tags = read(fixture(order, false).array());
            assertEquals("640", tags.get("PhotographicSensitivity"));
            assertEquals("0.008", tags.get("ExposureTime"));
            assertEquals("1.8", tags.get("FNumber"));
            assertEquals("475/100", tags.get("FocalLength"));
            assertEquals(4, tags.size());
        }
    }

    @Test public void followsStandardExifIfd() throws Exception {
        assertEquals("640", read(fixture(ByteOrder.LITTLE_ENDIAN, true).array()).get("PhotographicSensitivity"));
    }

    @Test public void skipsZeroDenominators() throws Exception {
        ByteBuffer b = fixture(ByteOrder.LITTLE_ENDIAN, false);
        b.putInt(164, 0);
        Map<String, String> tags = read(b.array());
        assertNull(tags.get("ExposureTime"));
        assertEquals("640", tags.get("PhotographicSensitivity"));
    }

    @Test public void toleratesCyclicIfdWithoutRecursion() throws Exception {
        ByteBuffer b = fixture(ByteOrder.LITTLE_ENDIAN, false);
        b.putInt(8 + 2 + 6 * 12, 8);
        assertEquals(4, read(b.array()).size());
    }

    @Test public void rejectsOutOfBoundsCaptureValue() throws Exception {
        ByteBuffer b = fixture(ByteOrder.LITTLE_ENDIAN, false);
        b.putInt(10 + 12 + 8, Integer.MAX_VALUE);
        try { read(b.array()); fail("Expected bounded metadata read"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("outside file")); }
    }

    @Test public void rejectsTruncatedAndNonTiffInputs() throws Exception {
        for (byte[] bytes : new byte[][]{new byte[0], new byte[]{'N', 'O', 42, 0}}) {
            try { read(bytes); fail("Expected invalid metadata"); }
            catch (IOException expected) { }
        }
    }
}
