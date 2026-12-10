package com.particlesdevs.photoncamera.api;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Metadata-only compatibility reader for classic TIFF DNGs with capture tags in IFD0.
 * TinyDNG writes these tags outside the standard EXIF sub-IFD; AndroidX ignores them.
 * Never reads pixel data or imports RAW orientation, dimensions, compression or calibration.
 */
final class DngCaptureMetadata {
    private final RandomAccessFile file;
    private final boolean little;
    private final Set<Long> visited = new HashSet<>();
    private final Map<String, String> tags = new HashMap<>();

    static Map<String, String> read(File source) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(source, "r")) {
            DngCaptureMetadata reader = new DngCaptureMetadata(file);
            reader.scan(reader.number(4), 0);
            return reader.tags;
        }
    }

    private DngCaptureMetadata(RandomAccessFile file) throws IOException {
        this.file = file;
        int a = file.readUnsignedByte(), b = file.readUnsignedByte();
        little = a == 'I' && b == 'I';
        if (!little && !(a == 'M' && b == 'M')) throw new IOException("Not TIFF metadata");
        if (number(2) != 42) throw new IOException("Not classic TIFF metadata");
    }

    private long number(int bytes) throws IOException {
        long value = 0;
        for (int i = 0; i < bytes; i++) {
            int shift = 8 * (little ? i : bytes - 1 - i);
            value |= (long) file.readUnsignedByte() << shift;
        }
        return value;
    }

    private void seek(long offset, long length) throws IOException {
        if (offset < 0 || length < 0 || offset > file.length() - length)
            throw new IOException("DNG metadata outside file");
        file.seek(offset);
    }

    private void scan(long offset, int depth) throws IOException {
        if (offset == 0 || visited.contains(offset)) return;
        if (depth >= 8 || visited.size() >= 32) throw new IOException("Too many DNG metadata IFDs");
        visited.add(offset);
        seek(offset, 2);
        int count = (int) number(2);
        if (count > 4096) throw new IOException("Too many DNG metadata entries");
        seek(offset + 2, count * 12L + 4);
        // Follow only metadata IFDs, not raster strips/tiles or arbitrary offsets.
        java.util.List<Long> children = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            long entry = offset + 2 + i * 12L;
            file.seek(entry);
            int tag = (int) number(2), type = (int) number(2);
            long n = number(4), value = number(4);
            if ((tag == 34665 || tag == 330) && (type == 4 || type == 13) && n > 0 && n <= 32) {
                seek(n == 1 ? entry + 8 : value, n * 4);
                for (int j = 0; j < n; j++) children.add(number(4));
                continue;
            }
            String name = name(tag);
            if (name == null || n == 0 || n > 1024) continue;
            int unit = type == 2 ? 1 : type == 3 ? 2 : type == 4 ? 4 : type == 5 || type == 10 ? 8 : 0;
            if (unit == 0 || (type != 2 && n != 1)) continue;
            seek(n * unit <= 4 ? entry + 8 : value, n * unit);
            String text;
            if (type == 2) {
                byte[] bytes = new byte[(int) n];
                file.readFully(bytes);
                int end = 0;
                while (end < bytes.length && bytes[end] != 0) end++;
                text = new String(bytes, 0, end, StandardCharsets.US_ASCII);
            } else if (type == 5 || type == 10) {
                long numerator = number(4), denominator = number(4);
                if (type == 10) { numerator = (int) numerator; denominator = (int) denominator; }
                if (denominator == 0) continue;
                // AndroidX accepts decimal strings for ExposureTime/FNumber and rationals for focal length.
                text = tag == 37386 ? numerator + "/" + denominator
                        : Double.toString((double) numerator / denominator);
            } else text = Long.toString(number(unit));
            if (!text.isEmpty()) tags.putIfAbsent(name, text);
        }
        file.seek(offset + 2 + count * 12L);
        long next = number(4);
        for (long child : children) scan(child, depth + 1);
        scan(next, depth + 1);
    }

    private static String name(int tag) {
        switch (tag) {
            case 270: return "ImageDescription";
            case 271: return "Make";
            case 272: return "Model";
            case 305: return "Software";
            case 306: return "DateTime";
            case 33432: return "Copyright";
            case 33434: return "ExposureTime";
            case 33437: return "FNumber";
            case 34855: return "PhotographicSensitivity";
            case 34864: return "SensitivityType";
            case 36867: return "DateTimeOriginal";
            case 37378: return "ApertureValue";
            case 37386: return "FocalLength";
            case 41987: return "WhiteBalance";
            default: return null;
        }
    }
}
