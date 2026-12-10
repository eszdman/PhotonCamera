package com.particlesdevs.photoncamera.gallery.helper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Shared destination names and filesystem publication without check-then-overwrite races. */
final class BurstPairFiles {
    final String dng, photo, photoMime;

    BurstPairFiles(String sourceName, int suffix, Path encoded) {
        // Follow the actual encoder output, including JPEG fallback on HEIC failure.
        boolean heic = encoded.getFileName().toString().endsWith(".heic");
        photo = ReprocessedJpegName.candidate(sourceName, suffix, heic ? "heic" : "jpg");
        photoMime = heic ? "image/heic" : "image/jpeg";
        dng = photo.substring(0, photo.lastIndexOf('.')) + ".dng";
    }

    String description() { return dng + " + " + photo; }

    static BurstPairFiles publish(Path directory, Path dng, Path photo, String sourceName) throws IOException {
        for (int suffix = 0; suffix < Integer.MAX_VALUE; suffix++) {
            BurstPairFiles names = new BurstPairFiles(sourceName, suffix, photo);
            Path rawTarget = directory.resolve(names.dng), photoTarget = directory.resolve(names.photo);
            boolean ownRaw = false, ownPhoto = false;
            try (OutputStream rawOut = reserve(rawTarget)) {
                ownRaw = true;
                try (OutputStream photoOut = reserve(photoTarget)) {
                    ownPhoto = true;
                    Files.copy(dng, rawOut);
                    Files.copy(photo, photoOut);
                }
            } catch (IOException | RuntimeException | Error failure) {
                if (ownPhoto) rollback(photoTarget, failure);
                if (ownRaw) rollback(rawTarget, failure);
                // A failed rollback/close must not be treated as just a collision or access denial.
                if (failure.getSuppressed().length != 0) throw new IOException("Cannot roll back burst pair", failure);
                if (!ownPhoto && failure instanceof FileAlreadyExistsException) continue;
                throw failure;
            }
            return names;
        }
        throw new IOException("No free burst pair filename");
    }

    private static OutputStream reserve(Path target) throws IOException {
        return Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    private static void rollback(Path owned, Throwable cause) {
        try { Files.deleteIfExists(owned); }
        catch (IOException | RuntimeException cleanup) { cause.addSuppressed(cleanup); }
    }
}
