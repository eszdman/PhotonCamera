package com.particlesdevs.photoncamera.util;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.Build;

import androidx.documentfile.provider.DocumentFile;

import java.io.IOException;
import java.io.OutputStream;
import java.util.UUID;

/** Saves burst archives through the same DCIM folder grant used for RAW video. */
public final class BurstArchiveStore {
    public static final String MIME_TYPE = "application/zip";

    private BurstArchiveStore() {}

    public static DocumentFile getRawFolder(Context context, boolean create) {
        DocumentFile photon = SimpleStorageHelper.getPhotonCameraFolder(context);
        if (photon != null) {
            DocumentFile raw = photon.findFile("Raw");
            return raw != null || !create ? raw : photon.createDirectory("Raw");
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (create) FileManager.sPHOTON_RAW_DIR.mkdirs();
            return DocumentFile.fromFile(FileManager.sPHOTON_RAW_DIR);
        }
        return null;
    }

    public static DocumentFile save(Context context, String stem, int frameCount,
                                     BurstArchive.FrameWriter writer) throws IOException {
        return publish(context, stem, ".zip", uri -> {
            OutputStream output = context.getContentResolver().openOutputStream(uri, "w");
            if (output == null) throw new IOException("Cannot open burst ZIP");
            BurstArchive.write(output, stem, frameCount, writer);
        });
    }

    public interface CrawFrames { void write(CrawWriter writer) throws IOException; }

    public static DocumentFile saveCraw(Context context, String stem, String metadata,
                                        CrawFrames frames) throws IOException {
        return publish(context, stem, ".craw", uri -> {
            try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "w")) {
                if (fd == null) throw new IOException("Cannot open burst CRAW");
                try (CrawWriter writer = CrawWriter.open(fd, metadata, 0, 0)) {
                    frames.write(writer);
                    if (writer.frameCount() == 0) throw new IOException("Burst has no RAW frames");
                }
            }
        });
    }

    private interface DocumentWriter { void write(Uri uri) throws IOException; }

    private static DocumentFile publish(Context context, String stem, String extension,
                                        DocumentWriter writer) throws IOException {
        DocumentFile folder = getRawFolder(context, true);
        if (folder == null || !folder.isDirectory()) {
            throw new IOException("No folder access to DCIM/PhotonCamera/Raw");
        }
        // Publish only after the container's index/trailer has been closed.
        // The gallery ignores .pending files, including interrupted exports.
        DocumentFile temporary = folder.createFile("application/octet-stream",
                ".burst-" + UUID.randomUUID() + ".pending");
        if (temporary == null) throw new IOException("Cannot create burst archive");
        boolean published = false;
        try {
            writer.write(temporary.getUri());
            String name = stem + "_burst" + extension;
            for (int suffix = 1; folder.findFile(name) != null; suffix++) {
                name = stem + "_burst_" + suffix + extension;
            }
            if (!temporary.renameTo(name)) throw new IOException("Cannot publish burst archive");
            published = true;
            return temporary;
        } finally {
            if (!published) temporary.delete();
        }
    }
}
