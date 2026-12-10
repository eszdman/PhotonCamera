package com.particlesdevs.photoncamera.processing.postpipeline;

import java.io.*;
import java.nio.file.Files;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads the capture writer's ordered DNG entries. Archive names never become filesystem paths. */
final class BurstZipReader {
    interface Consumer { void accept(File file) throws IOException; }
    private static final long MAX_FRAME = 256L << 20, MAX_TOTAL = 2L << 30;
    static void read(File archive, File cache, Consumer consumer) throws IOException {
        try (ZipFile zip = new ZipFile(archive)) {
            if (zip.size() < 1 || zip.size() > 128) throw new IOException("Invalid burst frame count");
            byte[] buf = new byte[65536]; long total = 0;
            File temp = File.createTempFile("burst-frame-", ".dng", cache);
            try {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Burst replay cancelled");
                    ZipEntry e = entries.nextElement();
                    if (e.isDirectory() || !e.getName().toLowerCase(Locale.ROOT).endsWith(".dng") || e.getSize() < 1 || e.getSize() > MAX_FRAME || (total += e.getSize()) > MAX_TOTAL)
                        throw new IOException("Unexpected or oversized entry in burst ZIP");
                    CRC32 crc = new CRC32(); long bytes = 0;
                    try (InputStream in = zip.getInputStream(e); OutputStream out = new FileOutputStream(temp)) {
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if ((bytes += n) > e.getSize()) throw new IOException("Oversized DNG in burst ZIP");
                            crc.update(buf,0,n); out.write(buf,0,n);
                        }
                    }
                    if (bytes != e.getSize() || crc.getValue() != e.getCrc()) throw new IOException("Damaged DNG in burst ZIP");
                    consumer.accept(temp);
                }
            } finally { Files.deleteIfExists(temp.toPath()); }
        }
    }
}
