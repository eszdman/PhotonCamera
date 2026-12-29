package com.particlesdevs.photoncamera.gallery.viewmodel;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.CRC32C;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.*;

public class BurstArchiveDetailsTest {
    private static final String NAME = "IMG_20260402_130405_burst_2";
    private static final String XMP = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">capture</x:xmpmeta>";
    private static final String CRAW_META = "{\"photon_burst_version\":1,"
            + "\"camera\":{\"make\":\"Photon\",\"model\":\"Test Camera\"},"
            + "\"sensor\":{\"width\":4000,\"height\":3000},"
            + "\"lens\":{\"apertures\":[1.8],\"focal_lengths\":[5.3,8.3],\"focal_length\":8.3}";

    @Test public void crawUsesContainerAndFirstFrameJsonWithoutReadingPixels() throws Exception {
        byte[] header = craw(CRAW_META + ",\"capture_datetime\":\"2025:01:02 03:04:05\","
                        + "\"image_description\":\"Capture parameters\\nFrameCount=4\","
                        + "\"xmp\":\"" + XMP.replace("\"", "\\\"") + "\"}",
                "{\"iso\":640,\"exposure_ns\":12500000}");
        ByteArrayInputStream input = new ByteArrayInputStream(Arrays.copyOf(header, header.length + 1000));
        BurstArchiveMetadata data = BurstArchiveMetadata.read(input, NAME + ".CRAW");
        assertEquals(1000, input.available());
        assertEquals("Photon", data.make);
        assertEquals("Test Camera", data.model);
        assertEquals("2025:01:02 03:04:05", data.date);
        assertEquals("Capture parameters\nFrameCount=4", data.description);
        assertEquals(XMP, data.xmp);
        assertEquals(4000, data.width);
        assertEquals(3000, data.height);
        assertEquals(640, data.iso);
        assertEquals(0.0125, data.exposure, 1e-10);
        assertEquals(1.8, data.aperture, 1e-10);
        assertEquals(8.3, data.focalLength, 1e-10);
    }

    @Test public void rawLensBurstReadsFlatMetadataAfterBothThumbnails() throws Exception {
        String name = "IMG_20261216_105601_856_BURST.craw";
        String meta = "{\"encoder\":\"RawLens-Burst\",\"extraData\":{\"recordingType\":\"BURST\"},"
                + "\"uniqueCameraModel\":\"Xiaomi 25080RABDG\",\"width\":8160,\"height\":6120}";
        byte[] archive = craw(meta, "{\"iso\":50,\"exposureTime\":891000,\"aperture\":1.7,\"focalLengthMm\":6.06}");
        int start = craw(meta, null).length;
        ByteBuffer data = ByteBuffer.allocate(archive.length + 104 + 40).order(ByteOrder.LITTLE_ENDIAN);
        data.put(archive, 0, start);
        for (int i = 0; i < 2; i++)
            data.put(new byte[]{'T','H','M','B'}).putInt(0).putLong(32).put(new byte[32]).putInt(0);
        data.put(archive, start, archive.length - start);
        ByteArrayInputStream input = new ByteArrayInputStream(data.array());
        BurstArchiveMetadata result = BurstArchiveMetadata.read(input, name);
        assertEquals(40, input.available());
        assertEquals("2026:12:16 10:56:01", result.date);
        assertEquals("Xiaomi 25080RABDG", result.model);
        assertEquals(8160, result.width);
        assertEquals(6120, result.height);
        assertEquals(50, result.iso);
        assertEquals(0.000891, result.exposure, 1e-10);
        assertEquals(1.7, result.aperture, 1e-10);
        assertEquals(6.06, result.focalLength, 1e-10);
        for (String invalid : new String[]{meta.replace("RawLens-Burst", "Other"), meta.replace("BURST", "VIDEO"),
                "{\"photon_burst_version\":2," + meta.substring(1)}) {
            assertThrows(IOException.class, () -> BurstArchiveMetadata.read(new ByteArrayInputStream(craw(invalid, null)), name));
        }
    }

    @Test public void videoDetailsReadPastAudioAndImuButNotPixels() throws Exception {
        String meta = "{\"generator\":\"PhotonCamera / CinematicRAWStudio-Encoder\","
                + "\"video\":{\"fps_num\":30,\"codec\":3},\"sensor\":{\"width\":512,\"height\":384}}";
        String name = "VID_20260402_130405_1.craw";
        byte[] archive = craw(meta, "{\"iso\":250}");
        int start = craw(meta, null).length;
        ByteBuffer data = ByteBuffer.allocate(archive.length + 4 * 52 + 50).order(ByteOrder.LITTLE_ENDIAN);
        data.put(archive, 0, start);
        for (String tag : new String[]{"AUDI", "IMU_", "AUDI", "LSHD"}) {
            data.put(tag.getBytes(StandardCharsets.US_ASCII)).putInt(0).putLong(32).put(new byte[32]).putInt(0);
        }
        data.put(archive, start, archive.length - start);
        ByteArrayInputStream input = new ByteArrayInputStream(data.array());
        BurstArchiveMetadata result = BurstArchiveMetadata.read(input, name);
        assertEquals(50, input.available());
        assertEquals(250, result.iso);
        assertEquals("2026:04:02 13:04:05", result.date);
        String external = meta.replace("PhotonCamera / CinematicRAWStudio-Encoder", "Other encoder");
        assertEquals(250, BurstArchiveMetadata.read(new ByteArrayInputStream(
                craw(external, "{\"iso\":250}")), name).iso);
        for (String invalid : new String[]{external.replace("\"codec\":3", "\"codec\":99"), external.replace("30", "0"),
                "{\"photon_burst_version\":2," + meta.substring(1)}) {
            assertThrows(IOException.class, () -> BurstArchiveMetadata.read(new ByteArrayInputStream(craw(invalid, null)), name));
        }
    }

    @Test public void sensorBurstWithoutVideoUsesTopLevelOrientationAndFrameExposure() throws Exception {
        String meta = "{\"orientation\":90,\"sensor\":{\"width\":4096,"
                + "\"height\":3072,\"bit_depth\":10,\"cfa\":\"BGGR\"}}";
        String frame = "{\"iso\":2334,\"exposure_ns\":60000000,\"focal_length\":5.59}";
        String name = "burst.craw";
        BurstArchiveMetadata data = BurstArchiveMetadata.read(new ByteArrayInputStream(craw(meta, frame)), name);
        assertEquals(4096, data.width);
        assertEquals(2334, data.iso);
        assertEquals(.06, data.exposure, 1e-9);
        assertEquals(5.59, data.focalLength, 1e-9);
        for (String invalid : new String[]{meta.replace("10", "12"), meta.replace("orientation", "other"),
                "{\"video\":{\"codec\":99,\"fps_num\":30}," + meta.substring(1)}) {
            assertThrows(IOException.class, () -> BurstArchiveMetadata.read(new ByteArrayInputStream(craw(invalid, frame)), name));
        }
    }

    @Test public void chronologicalBurstUsesSelectedAnchorInsteadOfEarliestFrame() throws Exception {
        byte[] archive = craw(CRAW_META + ",\"photon_anchor\":{\"iso\":320,\"exposure_ns\":5000000}}",
                "{\"iso\":100,\"exposure_ns\":1000000}");
        BurstArchiveMetadata data = BurstArchiveMetadata.read(new ByteArrayInputStream(archive), NAME + ".craw");
        assertEquals(320, data.iso);
        assertEquals(0.005, data.exposure, 1e-10);
    }

    @Test public void crawReadsAnchorAfterSourceAndCroppedShading() throws Exception {
        String meta = CRAW_META + "}";
        byte[] archive = craw(meta, "{\"iso\":250}");
        int start = craw(meta, null).length;
        ByteBuffer data = ByteBuffer.allocate(archive.length + 104).order(ByteOrder.LITTLE_ENDIAN);
        data.put(archive, 0, start);
        for (int i = 0; i < 2; i++) {
            data.put(new byte[]{'L','S','H','D'}).putInt(0).putLong(32).put(new byte[32]).putInt(0);
        }
        data.put(archive, start, archive.length - start);
        BurstArchiveMetadata result = BurstArchiveMetadata.read(new ByteArrayInputStream(data.array()), NAME + ".craw");
        assertEquals(250, result.iso);
    }

    @Test public void legacyCrawFallsBackToKnownDateAndKeepsOptionalFieldsAbsent() throws Exception {
        byte[] archive = craw(CRAW_META.replace(",\"focal_length\":8.3", "") + "}", null);
        BurstArchiveMetadata data = BurstArchiveMetadata.read(new ByteArrayInputStream(archive), NAME + ".craw");
        assertEquals("2026:04:02 13:04:05", data.date);
        assertEquals(0, data.focalLength, 0);
        assertEquals(0, data.iso);
        assertNull(data.description);
        assertNull(data.xmp);
        assertNull(BurstArchiveMetadata.captureDate("2026:02:30 12:00:00", "IMG_20260230_130405_burst.zip"));
        assertNull(BurstArchiveMetadata.captureDate(null, "different.zip"));
        assertEquals(data.date, BurstArchiveMetadata.captureDate(null, "IMG_20260402_130405_burst (1).craw"));
        assertEquals(data.date, BurstArchiveMetadata.captureDate(null, "IMG_20260402_130405_burst_2 (3).zip"));
    }

    @Test public void malformedCrawBoundsAndChecksumAreRejected() throws Exception {
        byte[] archive = craw(CRAW_META + "}", "{\"iso\":640}");
        byte[] oversized = archive.clone();
        ByteBuffer.wrap(oversized).order(ByteOrder.LITTLE_ENDIAN).putLong(24, 0x80000000L);
        assertThrows(IOException.class, () -> BurstArchiveMetadata.read(new ByteArrayInputStream(oversized), NAME + ".craw"));
        byte[] corrupt = archive.clone();
        corrupt[40] ^= 1;
        assertThrows(IOException.class, () -> BurstArchiveMetadata.read(new ByteArrayInputStream(corrupt), NAME + ".craw"));
        byte[] badFrame = archive.clone();
        ByteBuffer.wrap(badFrame).order(ByteOrder.LITTLE_ENDIAN).putInt(badFrame.length - "{\"iso\":640}".length() - 4, -1);
        BurstArchiveMetadata partial = BurstArchiveMetadata.read(new ByteArrayInputStream(badFrame), NAME + ".craw");
        assertEquals("Photon", partial.make);
        assertEquals(0, partial.iso);
    }

    @Test public void deflatedZipReadsFirstDngWithTinyDngTailIfd() throws Exception {
        byte[] first = dng(3 << 20, ByteOrder.LITTLE_ENDIAN, false);
        byte[] later = new byte[64 << 10];
        new Random(41).nextBytes(later);
        ByteArrayInputStream zip = new ByteArrayInputStream(zip(first, later, new byte[]{1, 2}));
        BurstArchiveMetadata data = BurstArchiveMetadata.read(zip, NAME + ".ZIP");
        assertEquals("Photon", data.make);
        assertEquals("TinyDNG", data.model);
        assertEquals("Line one\nLine two", data.description);
        assertEquals(XMP, data.xmp);
        assertEquals("2026:04:02 13:04:05", data.date);
        assertEquals(4000, data.width);
        assertEquals(3000, data.height);
        assertEquals(320, data.iso);
        assertEquals(0.01, data.exposure, 1e-10);
        assertEquals(1.8, data.aperture, 1e-10);
        assertEquals(4.5, data.focalLength, 1e-10);
        assertTrue("the rest of the archive is not read", zip.available() > 48 << 10);
    }

    @Test public void bigEndianHeadIfdUsesOriginalExifDateAndPreservesDescriptionWithoutXmp() throws Exception {
        byte[] first = dng(8, ByteOrder.BIG_ENDIAN, true);
        byte[] withPixels = Arrays.copyOf(first, first.length + (64 << 10));
        byte[] pixels = new byte[64 << 10];
        new Random(24).nextBytes(pixels);
        System.arraycopy(pixels, 0, withPixels, first.length, pixels.length);
        ByteArrayInputStream zip = new ByteArrayInputStream(zip(withPixels, null, null));
        BurstArchiveMetadata data = BurstArchiveMetadata.read(zip, "imported.zip");
        assertEquals("2024:12:01 02:03:04", data.date);
        assertEquals("Line one\nLine two", data.description);
        assertNull(data.xmp);
        assertEquals(320, data.iso);
        assertTrue("does not drain the pixel tail of the first DNG", zip.available() > 48 << 10);
    }

    @Test public void rejectsOutOfBudgetTiffOffsetAndZipPrelude() throws Exception {
        byte[] stub = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 0x4949).putShort((short) 42).putInt(BurstArchiveMetadata.MAX_FRAME_BYTES).array();
        assertThrows(IOException.class, () -> BurstArchiveMetadata.read(
                new ByteArrayInputStream(zip(stub, null, null)), NAME + ".zip"));
        byte[] excessivePrelude = new byte[(1 << 20) + 1];
        assertThrows(IOException.class, () -> BurstArchiveMetadata.read(new ByteArrayInputStream(
                zip(dng(8, ByteOrder.LITTLE_ENDIAN, false), null, excessivePrelude)), NAME + ".zip"));
    }

    @Test public void ignoresOversizedOptionalTiffTextWithoutLosingOtherTags() throws Exception {
        byte[] dng = dng(8, ByteOrder.LITTLE_ENDIAN, false);
        ByteBuffer.wrap(dng).order(ByteOrder.LITTLE_ENDIAN).putInt(10 + 2 * 12 + 4, Integer.MAX_VALUE);
        BurstArchiveMetadata data = BurstArchiveMetadata.read(new ByteArrayInputStream(zip(dng, null, null)), NAME + ".zip");
        assertNull(data.description);
        assertEquals("Photon", data.make);
        assertEquals(XMP, data.xmp);
    }

    private static byte[] craw(String metadata, String frame) throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(sink);
        out.write(new byte[]{'C', 'R', 'A', 'W', 0, 0, 2, 0});
        out.writeLong(0);
        byte[] json = metadata.getBytes(StandardCharsets.UTF_8);
        out.writeBytes("META");
        out.writeInt(0);
        out.writeLong(Long.reverseBytes(json.length));
        out.write(json);
        CRC32C crc = new CRC32C();
        crc.update(json, 0, json.length);
        out.writeInt(Integer.reverseBytes((int) crc.getValue()));
        if (frame != null) {
            byte[] first = frame.getBytes(StandardCharsets.UTF_8);
            out.writeBytes("FRAM");
            out.writeInt(0);
            out.writeLong(Long.reverseBytes(20L + first.length + 1000));
            out.writeLong(0);
            out.writeLong(0);
            out.writeInt(Integer.reverseBytes(first.length));
            out.write(first);
        }
        return sink.toByteArray();
    }

    private static byte[] dng(int ifd, ByteOrder order, boolean exif) {
        ByteBuffer bytes = ByteBuffer.allocate(ifd + 1024).order(order);
        bytes.putShort((short) (order == ByteOrder.LITTLE_ENDIAN ? 0x4949 : 0x4d4d)).putShort((short) 42).putInt(ifd);
        // TinyDNG's streaming writer places out-of-line tag data BEFORE its tail IFD.
        int extras = ifd > 2048 ? ifd - 1024 : ifd + 300;
        bytes.position(ifd);
        bytes.putShort((short) (exif ? 9 : 11));
        entry(bytes, 256, 4, 1, 4000);
        entry(bytes, 257, 4, 1, 3000);
        extras = textTag(bytes, 270, 2, extras, "Line one\nLine two\0");
        extras = textTag(bytes, 271, 2, extras, "Photon\0");
        extras = textTag(bytes, 272, 2, extras, "TinyDNG\0");
        if (exif) {
            extras = textTag(bytes, 306, 2, extras, "2000:01:01 01:01:01\0");
        } else {
            extras = textTag(bytes, 700, 1, extras, XMP);
        }
        if (exif) entry(bytes, 34665, 4, 1, ifd + 160);
        else {
            extras = rationalTag(bytes, 33434, extras, 1, 100);
            extras = rationalTag(bytes, 33437, extras, 18, 10);
            shortTag(bytes, 34855, 320);
            extras = rationalTag(bytes, 37386, extras, 45, 10);
        }
        bytes.putShort((short) 50706).putShort((short) 1).putInt(4).put(new byte[]{1, 3, 0, 0});
        if (exif) {
            // Give the mandatory tag count one unrelated, ignored field.
            entry(bytes, 51111, 4, 1, 0);
            bytes.position(ifd + 160);
            bytes.putShort((short) 2);
            shortTag(bytes, 34855, 320);
            extras = textTag(bytes, 36867, 2, extras, "2024:12:01 02:03:04\0");
        }
        return Arrays.copyOf(bytes.array(), Math.max(extras, bytes.position() + 4));
    }

    private static void entry(ByteBuffer bytes, int tag, int type, int count, int value) {
        bytes.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }

    private static void shortTag(ByteBuffer bytes, int tag, int value) {
        bytes.putShort((short) tag).putShort((short) 3).putInt(1).putShort((short) value).putShort((short) 0);
    }

    private static int rationalTag(ByteBuffer bytes, int tag, int offset, int numerator, int denominator) {
        entry(bytes, tag, 5, 1, offset);
        bytes.putInt(offset, numerator).putInt(offset + 4, denominator);
        return offset + 8;
    }

    private static int textTag(ByteBuffer bytes, int tag, int type, int offset, String text) {
        byte[] value = text.getBytes(StandardCharsets.UTF_8);
        entry(bytes, tag, type, value.length, offset);
        System.arraycopy(value, 0, bytes.array(), offset, value.length);
        return offset + value.length;
    }

    private static byte[] zip(byte[] first, byte[] second, byte[] prelude) throws IOException {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(sink)) {
            if (prelude != null) add(zip, "readme.txt", prelude);
            add(zip, "burst/first.DNG", first);
            if (second != null) add(zip, "burst/second.dng", second);
        }
        return sink.toByteArray();
    }

    private static void add(ZipOutputStream zip, String name, byte[] contents) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(contents);
        zip.closeEntry();
    }
}
