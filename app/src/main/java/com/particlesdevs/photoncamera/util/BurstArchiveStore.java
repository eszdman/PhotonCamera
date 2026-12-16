package com.particlesdevs.photoncamera.util;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import androidx.documentfile.provider.DocumentFile;

import com.anggrayudi.storage.file.DocumentFileCompat;
import com.anggrayudi.storage.file.StorageId;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;

/** Saves burst archives through the same DCIM folder grant used for RAW video. */
public final class BurstArchiveStore {
    public static final String MIME_TYPE = "application/zip";

    private BurstArchiveStore() {}

    public static DocumentFile getRawFolder(Context context, boolean create) {
        DocumentFile photon = SimpleStorageHelper.getPhotonCameraFolder(context);
        if (photon == null && create && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Import can be the first launch, before the camera creates its folders.
            String path = DocumentFileCompat.buildAbsolutePath(context, StorageId.PRIMARY,
                    SimpleStorageHelper.PHOTON_CAMERA_RELATIVE_PATH);
            photon = DocumentFileCompat.mkdirs(context, path, true, false);
        }
        if (photon != null) {
            DocumentFile raw = photon.findFile("Raw");
            return raw != null || !create ? raw : photon.createDirectory("Raw");
        }
        // CameraActivity requests legacy storage through Android 10 and a DCIM grant from 11.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            if (create) FileManager.sPHOTON_RAW_DIR.mkdirs();
            return DocumentFile.fromFile(FileManager.sPHOTON_RAW_DIR);
        }
        return null;
    }

    public static DocumentFile save(Context context, String stem, int frameCount,
                                     BurstArchive.FrameWriter writer) throws IOException {
        return publish(context, stem + "_burst", ".zip", uri -> {
            OutputStream output = context.getContentResolver().openOutputStream(uri, "w");
            if (output == null) throw new IOException("Cannot open burst ZIP");
            BurstArchive.write(output, stem, frameCount, writer);
        });
    }

    public interface CrawFrames { void write(CrawWriter writer) throws IOException; }

    public static DocumentFile saveCraw(Context context, String stem, String metadata,
                                        CrawFrames frames) throws IOException {
        return publish(context, stem + "_burst", ".craw", uri -> {
            try (ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "w")) {
                if (fd == null) throw new IOException("Cannot open burst CRAW");
                try (CrawWriter writer = CrawWriter.open(fd, metadata, 0, 0)) {
                    frames.write(writer);
                    if (writer.frameCount() == 0) throw new IOException("Burst has no RAW frames");
                }
            }
        });
    }

    /** Preserve the original container (including video, audio, and calibration chunks). */
    public static DocumentFile importCraw(Context context, Uri source, String displayName) throws IOException {
        return publish(context, CrawImport.stem(displayName), ".craw", uri -> {
            var resolver = context.getContentResolver();
            try (var input = resolver.openInputStream(source);
                 var output = resolver.openOutputStream(uri, "w")) {
                if (input == null || output == null) throw new IOException("Cannot open CRAW stream");
                CrawImport.copy(input, output);
            }
        });
    }

    private interface DocumentWriter { void write(Uri uri) throws IOException; }

    // Only the final rename is serialized. Keep a suffix counter per recent burst
    // rather than asking ExternalStorageProvider to enumerate every file in Raw.
    private static final LinkedHashMap<String, Integer> RECENT = new LinkedHashMap<>(8, 0.75f, true);

    private static String name(String base, String extension, int suffix) {
        return base + (suffix == 0 ? "" : "_" + suffix) + extension;
    }

    static void renameArchive(Context context, Uri folder, DocumentFile temporary, String base,
                              String extension) throws IOException {
        synchronized (RECENT) {
            String key = folder + "/" + base + extension;
            int suffix = RECENT.getOrDefault(key, 0);
            if ("file".equals(folder.getScheme())) {
                // Unlike SAF, File.renameTo can replace the target. Probe only exact candidates.
                while (new File(folder.getPath(), name(base, extension, suffix)).exists()) suffix++;
            } else if (!"com.android.externalstorage.documents".equals(folder.getAuthority())) {
                // Unknown providers need not disambiguate older files on rename.
                Set<String> matches = matchingNames(context, folder, base);
                while (matches.contains(name(base, extension, suffix))) suffix++;
            }
            // Android's primary storage provider uses buildUniqueFile on rename,
            // including for collisions after process restart or cache eviction.
            if (!temporary.renameTo(name(base, extension, suffix)))
                throw new IOException("Cannot publish burst archive");
            RECENT.put(key, suffix + 1);
            if (RECENT.size() > 8) RECENT.remove(RECENT.keySet().iterator().next());
        }
    }

    private static Set<String> matchingNames(Context context, Uri folder, String base) throws IOException {
        Set<String> matches = new HashSet<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(folder,
                DocumentsContract.getDocumentId(folder));
        String[] columns = {DocumentsContract.Document.COLUMN_DISPLAY_NAME};
        try (Cursor names = context.getContentResolver().query(children, columns, null, null, null)) {
            if (names == null) throw new IOException("Cannot list burst archive names");
            while (names.moveToNext()) {
                String name = names.getString(0);
                if (name != null && name.startsWith(base)) matches.add(name);
            }
        }
        return matches;
    }

    private static DocumentFile publish(Context context, String stem, String extension,
                                        DocumentWriter writer) throws IOException {
        long start = SystemClock.elapsedRealtime();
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
            long created = SystemClock.elapsedRealtime();
            writer.write(temporary.getUri());
            long written = SystemClock.elapsedRealtime();
            renameArchive(context, folder.getUri(), temporary, stem, extension);
            published = true;
            Log.d("BurstArchiveStore", extension + " ms: create=" + (created - start)
                    + " write=" + (written - created) + " publish=" + (SystemClock.elapsedRealtime() - written));
            return temporary;
        } finally {
            if (!published) temporary.delete();
        }
    }
}
