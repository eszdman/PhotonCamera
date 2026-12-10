package com.particlesdevs.photoncamera.gallery.viewmodel;

import com.particlesdevs.photoncamera.gallery.helper.ExifDescriptionDecoder;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Small classic-TIFF metadata reader for a streaming burst ZIP member. */
final class BurstDngMetadata {
    private static final int MAX_IFD_TAGS = 512;
    private static final int IFD_LOOKBEHIND = 2 << 20;
    private static final int MAX_METADATA_SPAN = IFD_LOOKBEHIND + (2 << 20);
    private static final int TAG_WIDTH = 256, TAG_HEIGHT = 257, TAG_DESCRIPTION = 270,
            TAG_MAKE = 271, TAG_MODEL = 272, TAG_DATETIME = 306, TAG_XMP = 700,
            TAG_EXIF_IFD = 34665, TAG_EXPOSURE = 33434, TAG_F_NUMBER = 33437, TAG_ISO = 34855,
            TAG_ORIGINAL_DATE = 36867, TAG_FOCAL_LENGTH = 37386, TAG_PIXEL_X = 40962,
            TAG_PIXEL_Y = 40963, TAG_DNG_VERSION = 50706;

    private BurstDngMetadata() {}

    static BurstArchiveMetadata read(InputStream input) throws IOException {
        DataInputStream in = new DataInputStream(input);
        byte[] bytes = new byte[8];
        in.readFully(bytes);
        ByteBuffer header = ByteBuffer.wrap(bytes);
        int order = header.getShort(0);
        if (order == 0x4949) header.order(ByteOrder.LITTLE_ENDIAN);
        else if (order != 0x4d4d) throw new IOException("Not a TIFF burst frame");
        if (header.getShort(2) != 42) throw new IOException("Unsupported TIFF burst frame");
        long ifdOffset = Integer.toUnsignedLong(header.getInt(4));
        if (ifdOffset < 8 || ifdOffset >= BurstArchiveMetadata.MAX_FRAME_BYTES) {
            throw new IOException("DNG IFD is outside the frame budget");
        }

        // PhotonCamera's TinyDNG puts the image strip first, then the data for long
        // tags, then IFD0. Keep a bounded window on both sides of IFD0 for that layout
        // and for header-first DNGs; discard the rest in small chunks. A DEFLATE ZIP
        // must inflate to reach those offsets but never allocates or interprets TIFF pixels.
        int base = ifdOffset <= IFD_LOOKBEHIND + bytes.length ? 0 : (int) ifdOffset - IFD_LOOKBEHIND;
        if (base != 0) discard(in, base - bytes.length);
        Window window = new Window(in, base, base == 0 ? bytes : new byte[0], header.order());
        Map<Integer, Tag> main = window.directory(ifdOffset);
        Tag version = main.get(TAG_DNG_VERSION);
        if (version == null || version.type != 1 || version.count != 4) {
            throw new IOException("Burst frame is not a DNG");
        }
        long exifOffset = window.integer(main.get(TAG_EXIF_IFD));
        Map<Integer, Tag> exif = exifOffset != ifdOffset ? window.directory(exifOffset) : Collections.emptyMap();

        BurstArchiveMetadata result = new BurstArchiveMetadata();
        result.make = window.text(main.get(TAG_MAKE));
        result.model = window.text(main.get(TAG_MODEL));
        result.description = window.text(main.get(TAG_DESCRIPTION));
        result.xmp = window.text(main.get(TAG_XMP));
        result.date = window.text(exif.get(TAG_ORIGINAL_DATE));
        if (result.date == null) result.date = window.text(main.get(TAG_ORIGINAL_DATE));
        if (result.date == null) result.date = window.text(main.get(TAG_DATETIME));
        result.width = window.positiveInt(exif.get(TAG_PIXEL_X));
        result.height = window.positiveInt(exif.get(TAG_PIXEL_Y));
        if (result.width == 0 || result.height == 0) {
            result.width = window.positiveInt(main.get(TAG_WIDTH));
            result.height = window.positiveInt(main.get(TAG_HEIGHT));
        }
        result.iso = window.positiveInt(exif.get(TAG_ISO));
        if (result.iso == 0) result.iso = window.positiveInt(main.get(TAG_ISO));
        result.exposure = rational(window, exif, main, TAG_EXPOSURE);
        result.aperture = rational(window, exif, main, TAG_F_NUMBER);
        result.focalLength = rational(window, exif, main, TAG_FOCAL_LENGTH);
        return result;
    }

    private static double rational(Window window, Map<Integer, Tag> exif, Map<Integer, Tag> main, int tag) throws IOException {
        double n = window.rational(exif.get(tag));
        return n > 0 ? n : window.rational(main.get(tag));
    }

    private static void discard(InputStream in, int bytes) throws IOException {
        byte[] scratch = new byte[32 << 10];
        while (bytes > 0) {
            BurstArchiveMetadata.checkInterrupted();
            int read = in.read(scratch, 0, Math.min(scratch.length, bytes));
            if (read < 0) throw new EOFException("Truncated burst DNG before IFD");
            bytes -= read;
        }
    }

    private static final class Tag {
        final int type, valueField;
        final long count, valueOffset;

        Tag(ByteBuffer data, int entry) {
            type = Short.toUnsignedInt(data.getShort(entry + 2));
            count = Integer.toUnsignedLong(data.getInt(entry + 4));
            valueField = entry + 8;
            valueOffset = Integer.toUnsignedLong(data.getInt(valueField));
        }
    }

    /** Retains only the region around IFD0. Reads incrementally to the requested tag, not to EOF. */
    private static final class Window {
        private final DataInputStream in;
        private final int base, limit;
        private final ByteOrder order;
        private ByteBuffer data;
        private int length;
        private boolean truncated;

        Window(DataInputStream in, int base, byte[] initial, ByteOrder order) {
            this.in = in;
            this.base = base;
            this.order = order;
            limit = Math.min(MAX_METADATA_SPAN, BurstArchiveMetadata.MAX_FRAME_BYTES - base);
            data = ByteBuffer.wrap(Arrays.copyOf(initial, Math.min(4096, limit))).order(order);
            length = initial.length;
        }

        private boolean fill(long offset, int bytes) throws IOException {
            long end = offset - base + bytes;
            if (offset < base || end > limit) return false;
            if (end <= length) return true;
            if (truncated) return false;
            if (end > data.capacity()) {
                int capacity = Math.min(limit, Math.max((int) end, data.capacity() * 2));
                data = ByteBuffer.wrap(Arrays.copyOf(data.array(), capacity)).order(order);
            }
            try {
                while (length < end) {
                    BurstArchiveMetadata.checkInterrupted();
                    int read = in.read(data.array(), length, (int) end - length);
                    if (read < 0) throw new EOFException("Truncated DNG metadata");
                    length += read;
                }
                return true;
            } catch (EOFException e) {
                truncated = true;
                return false;
            }
        }

        Map<Integer, Tag> directory(long offset) throws IOException {
            if (offset < 8 || !fill(offset, 2)) return Collections.emptyMap();
            int start = (int) (offset - base);
            int count = Short.toUnsignedInt(data.getShort(start));
            if (count > MAX_IFD_TAGS || !fill(offset + 2, count * 12)) return Collections.emptyMap();
            Map<Integer, Tag> directory = new HashMap<>();
            for (int i = 0; i < count; i++) {
                int entry = start + 2 + i * 12;
                directory.putIfAbsent(Short.toUnsignedInt(data.getShort(entry)), new Tag(data, entry));
            }
            return directory;
        }

        private int locate(Tag tag, int bytes) throws IOException {
            if (bytes <= 4) return tag.valueField;
            return tag.valueOffset >= 8 && fill(tag.valueOffset, bytes) ? (int) (tag.valueOffset - base) : -1;
        }

        String text(Tag tag) throws IOException {
            if (tag == null || tag.count < 1 || tag.count > BurstArchiveMetadata.MAX_TEXT_BYTES
                    || (tag.type != 1 && tag.type != 2 && tag.type != 7)) return null; // BYTE/ASCII/UNDEFINED
            int start = locate(tag, (int) tag.count);
            if (start < 0) return null;
            String text = ExifDescriptionDecoder.decode(Arrays.copyOfRange(data.array(), start, start + (int) tag.count));
            return text.isEmpty() ? null : text;
        }

        long integer(Tag tag) {
            if (tag == null || tag.count != 1) return 0;
            if (tag.type == 3) return Short.toUnsignedInt(data.getShort(tag.valueField));
            if (tag.type == 4 || tag.type == 13) return Integer.toUnsignedLong(data.getInt(tag.valueField));
            return 0;
        }

        int positiveInt(Tag tag) {
            long n = integer(tag);
            return n <= Integer.MAX_VALUE ? (int) n : 0;
        }

        double rational(Tag tag) throws IOException {
            if (tag == null || tag.count != 1 || (tag.type != 5 && tag.type != 10)) return 0;
            int start = locate(tag, 8);
            if (start < 0) return 0;
            long numerator = tag.type == 5 ? Integer.toUnsignedLong(data.getInt(start)) : data.getInt(start);
            long denominator = tag.type == 5 ? Integer.toUnsignedLong(data.getInt(start + 4)) : data.getInt(start + 4);
            return numerator > 0 && denominator > 0 ? (double) numerator / denominator : 0;
        }
    }
}
