package com.particlesdevs.photoncamera.gallery.helper;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.io.OutputStream;

/** Pure Java naming/publication policy, shared by filesystem and MediaStore outputs. */
public final class ReprocessedJpegName {
    private ReprocessedJpegName() {}

    public static String candidate(String sourceName, int suffix) {
        return candidate(sourceName, suffix, "jpg");
    }

    public static String candidate(String sourceName, int suffix, String extension) {
        if (!"jpg".equals(extension) && !"heic".equals(extension)) throw new IllegalArgumentException("Unsupported extension");
        if (suffix < 0) throw new IllegalArgumentException("Negative suffix");
        String name = sourceName == null ? "RAW" : new File(sourceName).getName();
        // Provider display names must never introduce a directory traversal.
        name = name.replace('\\', '_');
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        if (stem.isEmpty() || stem.equals(".") || stem.equals("..")) stem = "RAW";
        return stem + (suffix == 0 ? "" : "_" + suffix) + "." + extension;
    }

    /** CREATE_NEW is the reservation: even another concurrent publisher cannot overwrite a file. */
    public static Path publish(Path encoded, Path directory, String sourceName) throws IOException {
        String extension = encoded.getFileName().toString().endsWith(".heic") ? "heic" : "jpg";
        for (int suffix = 0; suffix < Integer.MAX_VALUE; suffix++) {
            Path target = directory.resolve(candidate(sourceName, suffix, extension));
            OutputStream stream;
            try {
                stream = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException collision) {
                continue;
            }
            try (OutputStream out = stream) {
                Files.copy(encoded, out);
            } catch (IOException | RuntimeException failure) {
                // This exact target was created by us, never an existing user file.
                Files.deleteIfExists(target);
                throw failure;
            }
            return target;
        }
        throw new IOException("No free JPEG filename");
    }
}
