package com.particlesdevs.photoncamera.util;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Streaming checks for externally supplied CRAW v0.2 files. No seeks or frame allocations. */
public final class CrawImport {
    private static final long MAGIC = 0x4352415700000200L;
    private static final int META = 0x4d455441, FRAM = 0x4652414d, INDX = 0x494e4458;

    private CrawImport() {}

    static String stem(String name) {
        if (name == null) return "Imported";
        String base = name.replaceFirst("(?i)\\.craw$", "")
                .replaceAll("[\\p{Cntrl}\\p{Cf}\\\\/:*?\"<>|]", "_").trim().replaceFirst("^[. ]+", "");
        if (base.isEmpty() || base.getBytes(StandardCharsets.UTF_8).length > 220) return "Imported";
        return base;
    }

    /** A missing or unsupported thumbnail must not prevent import. */
    public static void checkPrefix(BufferedInputStream input) throws IOException {
        input.mark(32);
        DataInputStream in = new DataInputStream(input);
        if (in.readLong() != MAGIC) throw new IOException("Unsupported CRAW version");
        in.readLong();
        if (in.readInt() != META || in.readInt() != 0 || Long.reverseBytes(in.readLong()) < 2)
            throw new IOException("Invalid CRAW metadata header");
        input.reset();
    }

    // Recheck on copy: a provider can return different bytes on its second open.
    static void copy(InputStream source, OutputStream output) throws IOException {
        BufferedInputStream buffered = new BufferedInputStream(source, 128 << 10);
        checkPrefix(buffered);
        DataInputStream in = new DataInputStream(buffered);
        byte[] header = new byte[16];
        ByteBuffer fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        byte[] buffer = new byte[128 << 10];
        in.readFully(header);
        output.write(header);
        long position = 16;
        boolean hasFrame = false;
        long entries = 0;
        var checksum = CrawChecksum.create();
        while (true) {
            in.readFully(header);
            int tag = Integer.reverseBytes(fields.getInt(0));
            long size = fields.getLong(8);
            if (fields.getInt(4) != 0 || size < 0 || size > Long.MAX_VALUE - position - 20)
                throw new IOException("Invalid CRAW chunk");
            if (tag == FRAM && size > 0) hasFrame = true;
            if (tag == INDX && (!hasFrame || size != 4 + entries * 24))
                throw new IOException("Invalid CRAW index size");
            output.write(header);
            checksum.reset();
            for (long remaining = size; remaining > 0;) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                int count = (int) Math.min(remaining, buffer.length);
                in.readFully(buffer, 0, count);
                if (tag == INDX && remaining == size && Integer.toUnsignedLong(
                        ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN).getInt()) != entries)
                    throw new IOException("Invalid CRAW entry count");
                checksum.update(buffer, 0, count);
                output.write(buffer, 0, count);
                remaining -= count;
            }
            in.readFully(header, 0, 4);
            if (fields.getInt(0) != (int) checksum.getValue()) throw new IOException("Invalid CRAW checksum");
            output.write(header, 0, 4);
            if (tag == INDX) {
                in.readFully(header);
                if (fields.getLong(0) != position || Long.reverseBytes(fields.getLong(8)) != 0x43524157454e4400L
                        || in.read() != -1) throw new IOException("Invalid CRAW trailer");
                output.write(header);
                return;
            }
            if (tag != META) entries++;
            position += size + 20;
        }
    }
}
