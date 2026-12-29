package com.particlesdevs.photoncamera.gallery.viewmodel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.particlesdevs.photoncamera.gallery.files.RawInputType;
import com.particlesdevs.photoncamera.processing.ImagePath;
import com.particlesdevs.photoncamera.util.CrawChecksum;
import com.particlesdevs.photoncamera.util.CrawMetadata;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Metadata-only read of a burst or CRAW stream. Never stages an embedded RAW frame. */
final class BurstArchiveMetadata {
    static final int MAX_FRAME_BYTES = 256 << 20;
    static final int MAX_TEXT_BYTES = 64 << 10;
    private static final int MAX_CRAW_JSON_BYTES = 4 << 20;
    private static final int MAX_ZIP_PRELUDE_BYTES = 1 << 20;
    private static final int MAX_ZIP_ENTRIES_TO_SCAN = 32;
    // Also cap input bytes: a DEFLATE stream can consume bytes without producing output.
    private static final long MAX_ZIP_INPUT_BYTES = MAX_FRAME_BYTES + (4L << 20);
    private static final byte[] CRAW_V2 = {'C', 'R', 'A', 'W', 0, 0, 2, 0};
    private static final int META = 0x4d455441, FRAM = 0x4652414d;
    private static final DateTimeFormatter EXIF_DATE = DateTimeFormatter
            .ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);

    String make, model, date, description, xmp;
    int width, height, iso;
    double exposure, aperture, focalLength;

    /** The caller owns the supplied stream. */
    static BurstArchiveMetadata read(InputStream input, String displayName) throws IOException {
        BurstArchiveMetadata data;
        RawInputType type = RawInputType.of(displayName);
        if (type == RawInputType.CRAW) data = readCraw(new DataInputStream(input));
        else if (type == RawInputType.ZIP) data = readZip(input);
        else throw new IOException("Not a burst archive");
        data.date = captureDate(data.date, displayName);
        return data;
    }

    static String captureDate(String date, String displayName) {
        if (date != null && date.length() == 19) {
            try {
                return LocalDateTime.parse(date, EXIF_DATE).format(EXIF_DATE);
            } catch (DateTimeParseException ignored) {
                // Fall back only to a validated PhotonCamera burst filename.
            }
        }
        return ImagePath.archiveCaptureDateTime(displayName);
    }

    private static BurstArchiveMetadata readCraw(DataInputStream in) throws IOException {
        byte[] signature = new byte[8];
        in.readFully(signature);
        if (!Arrays.equals(signature, CRAW_V2)) throw new IOException("Unsupported CRAW header");
        in.readLong(); // Reserved file header bytes.
        if (in.readInt() != META || in.readInt() != 0) throw new IOException("Missing CRAW META");
        long size = Long.reverseBytes(in.readLong());
        byte[] meta = readJsonBytes(in, size, MAX_CRAW_JSON_BYTES);
        var checksum = CrawChecksum.create();
        checksum.update(meta, 0, meta.length);
        if (unsignedInt(in) != checksum.getValue()) throw new IOException("Invalid CRAW META checksum");
        JsonObject root = parseJson(meta);
        JsonObject video = object(root.get("video"));
        boolean photonStill = root.has("photon_burst_version");
        boolean rawLens = !photonStill && CrawMetadata.isRawLensBurst(text(root, "encoder"),
                text(object(root.get("extraData")), "recordingType"));
        boolean still = photonStill || rawLens;
        JsonObject sensor = rawLens ? root : object(root.get("sensor"));
        boolean sensorBurst = !root.has("video") && root.has("orientation")
                && CrawMetadata.supportsFrameDepth(integer(sensor, "bit_depth"));
        if (photonStill && integer(root, "photon_burst_version") != 1
                || !still && !sensorBurst && !CrawMetadata.isVideo(integer(video, "fps_num"), integer(video, "codec")))
            throw new IOException("Not a supported CRAW archive");

        BurstArchiveMetadata result = new BurstArchiveMetadata();
        JsonObject camera = object(root.get("camera"));
        result.make = text(camera, "make");
        result.model = rawLens ? text(root, "uniqueCameraModel") : text(camera, "model");
        if (rawLens && result.model == null) result.model = text(root, "UniqueCameraModel");
        result.width = integer(sensor, "width");
        result.height = integer(sensor, "height");
        result.date = text(root, "capture_datetime");
        result.description = text(root, "image_description");
        result.xmp = text(root, "xmp");

        // Chronological archives describe the merge anchor separately. Older files
        // place it first. Read only the fixed prefix and JSON,
        // stopping before any pixel payload. The frame CRC covers pixels too, so it cannot
        // be verified by this metadata-only reader; replay performs full frame validation.
        JsonObject frame = object(root.get("photon_anchor"));
        if (frame == null) try {
            int tag = in.readInt();
            // Video can also have queued audio and motion samples before its first frame.
            final int lshd = 0x4c534844, thmb = 0x54484d42, audi = 0x41554449, imu = 0x494d555f;
            long remaining = 3L * MAX_CRAW_JSON_BYTES;
            for (int i = 0; i < (still ? 3 : 64); i++) {
                if (tag != lshd && tag != thmb && (still || (tag != audi && tag != imu))) break;
                if (in.readInt() != 0) throw new IOException("Invalid CRAW chunk flags");
                long bytes = Long.reverseBytes(in.readLong());
                if (bytes < (tag == thmb ? 12 : 16) || bytes > MAX_CRAW_JSON_BYTES || (remaining -= bytes) < 0
                        || in.skipBytes((int) bytes + 4) != bytes + 4)
                    throw new IOException("Invalid CRAW prefix chunk");
                tag = in.readInt();
            }
            if (tag == FRAM && in.readInt() == 0) {
                long frameSize = Long.reverseBytes(in.readLong());
                if (frameSize >= 20 && frameSize <= MAX_FRAME_BYTES && in.readLong() == 0) {
                    in.readLong(); // Timestamp; the container carries the wall-clock capture date.
                    long jsonSize = unsignedInt(in);
                    frame = parseJson(readJsonBytes(in, jsonSize, frameSize - 20));
                }
            }
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException ignored) {
            // Incomplete optional frame metadata does not hide valid container details.
        }
        result.iso = integer(frame, "iso");
        result.exposure = number(frame, rawLens ? "exposureTime" : "exposure_ns") * 1e-9;
        JsonObject lens = object(root.get("lens"));
        result.aperture = lensValue(lens, frame, "aperture", "apertures");
        result.focalLength = rawLens ? number(frame, "focalLengthMm")
                : lensValue(lens, frame, "focal_length", "focal_lengths");
        return result;
    }

    private static byte[] readJsonBytes(DataInputStream in, long size, long available) throws IOException {
        if (size < 2 || size > MAX_CRAW_JSON_BYTES || size > available) {
            throw new IOException("Invalid CRAW JSON length");
        }
        byte[] bytes = new byte[(int) size];
        in.readFully(bytes);
        checkInterrupted();
        return bytes;
    }

    private static JsonObject parseJson(byte[] bytes) throws IOException {
        try {
            JsonObject parsed = object(JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)));
            if (parsed != null) return parsed;
            throw new IOException("Expected a CRAW JSON object");
        } catch (JsonParseException e) {
            throw new IOException("Invalid CRAW JSON", e);
        }
    }

    private static long unsignedInt(DataInputStream in) throws IOException {
        return Integer.toUnsignedLong(Integer.reverseBytes(in.readInt()));
    }

    private static JsonObject object(JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static String text(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return null;
        String text = value.getAsString();
        return text.length() <= MAX_TEXT_BYTES && !text.trim().isEmpty() ? text.trim() : null;
    }

    private static double number(JsonObject object, String key) {
        return number(object == null ? null : object.get(key));
    }

    private static double number(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return 0;
        try {
            double n = value.getAsDouble();
            return Double.isFinite(n) && n > 0 ? n : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int integer(JsonObject object, String key) {
        double n = number(object, key);
        return n <= Integer.MAX_VALUE && n == (int) n ? (int) n : 0;
    }

    private static double lensValue(JsonObject lens, JsonObject frame, String key, String available) {
        double selected = number(frame, key);
        if (selected > 0) return selected;
        selected = number(lens, key);
        if (selected > 0 || lens == null) return selected;
        JsonElement values = lens.get(available);
        if (values == null || !values.isJsonArray()) return 0;
        JsonArray array = values.getAsJsonArray();
        return array.size() == 1 ? number(array.get(0)) : 0; // Never guess a variable lens setting.
    }

    private static BurstArchiveMetadata readZip(InputStream input) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(new ZipBudget(input)))) {
            int prelude = MAX_ZIP_PRELUDE_BYTES;
            ZipEntry entry;
            for (int index = 0; index < MAX_ZIP_ENTRIES_TO_SCAN && (entry = zip.getNextEntry()) != null; index++) {
                if (!entry.isDirectory() && RawInputType.of(entry.getName()) == RawInputType.DNG) {
                    if (entry.getSize() > MAX_FRAME_BYTES) throw new IOException("Burst DNG is too large");
                    // Returning closes the stream, not the entry: closeEntry() would drain remaining pixels.
                    return BurstDngMetadata.read(zip);
                }
                if (entry.getSize() > prelude) throw new IOException("Cannot reach first burst DNG within budget");
                byte[] discard = new byte[8192];
                int count;
                while ((count = zip.read(discard, 0, Math.min(discard.length, prelude + 1))) != -1) {
                    prelude -= count;
                    if (prelude < 0) throw new IOException("Cannot reach first burst DNG within budget");
                    checkInterrupted();
                }
            }
        }
        throw new IOException("No embedded DNG in burst ZIP");
    }

    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Burst details cancelled");
    }

    private static final class ZipBudget extends FilterInputStream {
        private long remaining = MAX_ZIP_INPUT_BYTES;

        ZipBudget(InputStream source) {
            super(source);
        }

        @Override public int read() throws IOException {
            checkInterrupted();
            if (remaining == 0) throw new EOFException("Burst ZIP read budget exceeded");
            int read = in.read();
            if (read >= 0) remaining--;
            return read;
        }

        @Override public void close() {
            // Closing the inflater must not close the caller's archive stream.
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            checkInterrupted();
            if (length == 0) return 0;
            if (remaining == 0) throw new EOFException("Burst ZIP read budget exceeded");
            int read = in.read(buffer, offset, (int) Math.min(length, remaining));
            if (read > 0) remaining -= read;
            return read;
        }
    }
}
