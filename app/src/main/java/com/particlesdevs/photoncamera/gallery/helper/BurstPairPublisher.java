package com.particlesdevs.photoncamera.gallery.helper;

import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.OperationApplicationException;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.RemoteException;
import android.provider.MediaStore;
import android.util.Log;

import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Publishes two new outputs with one stem. Invoke on the gallery's worker thread. */
public final class BurstPairPublisher {
    private static final String TAG = "BurstPairPublisher";
    private static final String DNG = "image/x-adobe-dng";
    private BurstPairPublisher() {}

    /** Returns both published display names; the caller retains ownership of the staged inputs. */
    public static String publish(Context context, Path dng, Path encoded, String originalPath,
                                 String sourceName) throws IOException {
        File parent = originalPath == null || originalPath.isEmpty() ? null : new File(originalPath).getParentFile();
        if (parent != null && parent.isDirectory() && parent.canWrite()) {
            BurstPairFiles pair = null;
            try { pair = BurstPairFiles.publish(parent.toPath(), dng, encoded, sourceName); }
            catch (AccessDeniedException | SecurityException denied) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw denied;
                Log.i(TAG, "Source folder is read-only; publishing to MediaStore", denied);
            }
            if (pair != null) return scan(context, parent.toPath(), pair);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            return publishMediaStore(context.getContentResolver(), dng, encoded, sourceName);
        Path directory = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                "PhotonCamera").toPath();
        Files.createDirectories(directory);
        return scan(context, directory, BurstPairFiles.publish(directory, dng, encoded, sourceName));
    }

    private static String scan(Context context, Path directory, BurstPairFiles pair) {
        CountDownLatch scanned = new CountDownLatch(2);
        String[] paths = {directory.resolve(pair.dng).toString(), directory.resolve(pair.photo).toString()};
        try {
            MediaScannerConnection.scanFile(context, paths, new String[]{DNG, pair.photoMime}, (path, uri) -> {
                if (uri == null) Log.w(TAG, "Not indexed: " + path);
                scanned.countDown();
            });
            if (!scanned.await(15, TimeUnit.SECONDS)) Log.w(TAG, "Timed out indexing " + pair.description());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "Interrupted indexing published pair", interrupted);
        } catch (RuntimeException failure) {
            Log.w(TAG, "Cannot request scan of published pair", failure);
        }
        // An indexing failure after successful publication must not trigger another write.
        return pair.description();
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private static String publishMediaStore(ContentResolver resolver, Path dng, Path encoded, String sourceName) throws IOException {
        Uri collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String folder = Environment.DIRECTORY_DCIM + "/PhotonCamera/";
        final String name = MediaStore.MediaColumns.DISPLAY_NAME;
        int renamedAttempts = 0;
        for (int suffix = 0; suffix < Integer.MAX_VALUE; suffix++) {
            BurstPairFiles pair = new BurstPairFiles(sourceName, suffix, encoded);
            try (Cursor rows = resolver.query(collection, new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + name + " IN (?,?)",
                    new String[]{folder, pair.dng, pair.photo}, null)) {
                if (rows == null) throw new IOException("Cannot check destination filenames");
                if (rows.moveToFirst()) continue;
            }
            Uri raw = null, photo = null;
            try {
                raw = insert(resolver, collection, folder, pair.dng, DNG);
                photo = insert(resolver, collection, folder, pair.photo, pair.photoMime);
                requireName(resolver, raw, pair.dng);
                requireName(resolver, photo, pair.photo);
                copy(resolver, raw, dng);
                copy(resolver, photo, encoded);
                ArrayList<ContentProviderOperation> publish = new ArrayList<>(2);
                for (Uri uri : new Uri[]{raw, photo}) {
                    publish.add(ContentProviderOperation.newUpdate(uri).withValue(MediaStore.MediaColumns.IS_PENDING, 0)
                            .withExpectedCount(1).build());
                }
                try { resolver.applyBatch(MediaStore.AUTHORITY, publish); }
                catch (OperationApplicationException | RemoteException e) { throw new IOException("Cannot publish burst pair", e); }
                // MediaProvider can rename an item on insert OR when making a pending item visible.
                requireName(resolver, raw, pair.dng);
                requireName(resolver, photo, pair.photo);
                return pair.description();
            } catch (IOException | RuntimeException | Error failure) {
                remove(resolver, photo, failure);
                remove(resolver, raw, failure);
                if (failure.getSuppressed().length != 0) throw new IOException("Cannot roll back burst pair", failure);
                if (failure instanceof RenamedException && ++renamedAttempts < 16) continue;
                throw failure;
            }
        }
        throw new IOException("No free burst pair filename");
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private static Uri insert(ContentResolver r, Uri collection, String folder, String name, String mime) throws IOException {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, folder);
        v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri created = r.insert(collection, v);
        if (created == null) throw new IOException("Cannot create " + name);
        return created;
    }

    private static final class RenamedException extends IOException {
        RenamedException(String expected) { super("Destination name unavailable: " + expected); }
    }

    private static void requireName(ContentResolver r, Uri uri, String expected) throws IOException {
        try (Cursor row = r.query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            if (row == null || !row.moveToFirst()) throw new IOException("Cannot inspect newly created output");
            if (!expected.equals(row.getString(0))) throw new RenamedException(expected);
        }
    }

    private static void copy(ContentResolver r, Uri dest, Path source) throws IOException {
        try (OutputStream out = r.openOutputStream(dest, "w")) {
            if (out == null) throw new IOException("Cannot open paired output");
            Files.copy(source, out);
        }
    }

    private static void remove(ContentResolver r, Uri owned, Throwable cause) {
        if (owned == null) return;
        try { r.delete(owned, null, null); }
        catch (RuntimeException cleanup) { cause.addSuppressed(cleanup); }
    }
}
