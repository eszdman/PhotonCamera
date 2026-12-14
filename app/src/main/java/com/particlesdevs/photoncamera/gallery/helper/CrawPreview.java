package com.particlesdevs.photoncamera.gallery.helper;

import android.graphics.Bitmap;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Streaming CRAW v0.2 prefix reader for local files and non-seekable SAF streams. */
final class CrawPreview {
    private static final int META = 0x4d455441, THMB = 0x54484d42, FRAM = 0x4652414d;
    private static final int MAX_CHUNK = 4 << 20;

    static Bitmap read(InputStream source) throws IOException {
        DataInputStream in = new DataInputStream(source);
        if (in.readLong() != 0x4352415700000200L) throw new IOException("Unsupported CRAW header");
        in.readLong(); // Reserved
        long remaining = 12 << 20;
        for (int i = 0; i < 32; i++) {
            int tag = in.readInt();
            if (tag == FRAM) break; // Never read or skip over a RAW frame.
            if ((i == 0) != (tag == META) || in.readInt() != 0) throw new IOException("Invalid CRAW prefix");
            long size = Long.reverseBytes(in.readLong());
            if (size < 0 || size > MAX_CHUNK || size > remaining) throw new IOException("Invalid CRAW chunk size");
            remaining -= size;
            if (tag == THMB && size >= 12) {
                byte[] payload = new byte[(int) size];
                in.readFully(payload);
                int checksum = Integer.reverseBytes(in.readInt());
                if (payload[8] == (byte) 0xff) continue; // A JPEG may precede the CRAW RGB form.
                System.loadLibrary("craw");
                int[] dimensions = new int[2];
                int[] pixels = nativeDecode(payload, checksum, dimensions);
                return Bitmap.createBitmap(pixels, dimensions[0], dimensions[1], Bitmap.Config.ARGB_8888);
            }
            // Providers need not implement seeking, and skip() may make no progress.
            int bytes = (int) size + 4;
            while (bytes > 0) {
                int skipped = in.skipBytes(bytes);
                if (skipped == 0) {
                    in.readByte();
                    skipped = 1;
                }
                bytes -= skipped;
            }
        }
        throw new IOException("No embedded CRAW preview");
    }

    private static native int[] nativeDecode(byte[] payload, int crc, int[] dimensions) throws IOException;
}
