package com.particlesdevs.photoncamera.gallery.files;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.IntentSender;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.MediaStore;
import com.particlesdevs.photoncamera.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;

import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.gallery.interfaces.ImagesDeletedCallback;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.util.BurstArchiveStore;
import com.particlesdevs.photoncamera.util.FileManager;

import java.io.File;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Created by Vibhor Srivastava on October 13, 2021
 */
public class GalleryFileOperations {
    public static final int REQUEST_PERM_DELETE = 1010;
    private static final String[] INCLUDED_IMAGE_FOLDERS = new String[]{"%DCIM/PhotonCamera/%", "%DCIM/PhotonCamera/Raw/%", "%DCIM/Camera/%"};
    private static final Map<Activity, List<ImageFile>> PENDING_ARCHIVE_DELETIONS = new WeakHashMap<>();

    public static List<ImagesFolder> fetchSelectedFolders(ContentResolver resolver) {
        List<ImagesFolder> folders = FindAllFoldersWithImages(resolver);
        List<String> selectedIds = new ArrayList<>();
        try {
            selectedIds.addAll(PreferenceKeys.getStringSet(PreferenceKeys.Key.FOLDERS_LIST));
        } catch (Exception e) {
            Log.d("GalleryFileOperations", "Could not read selected folders: " + e);
        }
        if (selectedIds.isEmpty()) {
            selectedIds.add("Camera");
            selectedIds.add("Raw");
        }
        folders.removeIf(folder -> !selectedIds.contains(String.valueOf(folder.folderId))
                && !selectedIds.contains(folder.folderName));
        return folders;
    }

    @Nullable
    public static ImageFile fetchLatestImage(ContentResolver contentResolver) {
        ImageFile imageFile = null;

        String[] projection = new String[]{MediaStore.MediaColumns.DATA,MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.SIZE};

        String selectionColumn = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? MediaStore.Images.Media.RELATIVE_PATH : MediaStore.Images.Media.DATA;
        String selection = selectionColumn + " like ? OR " + selectionColumn + " like ? OR " + selectionColumn + " like ?";
        String[] selectionArgs = INCLUDED_IMAGE_FOLDERS;

        String sortOrder = MediaStore.Images.Media.DATE_ADDED + " DESC";

        final Cursor cursor = contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder);
        if (cursor != null) {
            int idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
            int dateModifiedColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED);
            int displayNameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME);
            int sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE);
            int dataColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA);

            if (cursor.moveToFirst()) {
                long id = cursor.getLong(idColumn);
                Uri contentUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                String displayName = cursor.getString(displayNameColumn);
                long dateModified = TimeUnit.SECONDS.toMillis(cursor.getLong(dateModifiedColumn));
                long size = cursor.getLong(sizeColumn);
                String absolutePath=cursor.getString(dataColumn);
                imageFile = new ImageFile(id, contentUri, displayName, dateModified, size,absolutePath);
            }
            cursor.close();
        }
        // Videos may be newer than the latest image; prefer whichever was added last.
        final Cursor videoCursor = contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection, selection, selectionArgs, sortOrder);
        if (videoCursor != null) {
            try {
                int idColumn = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID);
                int dateModifiedColumn = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED);
                int displayNameColumn = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME);
                int sizeColumn = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE);
                int dataColumn = videoCursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA);
                if (videoCursor.moveToFirst()) {
                    long id = videoCursor.getLong(idColumn);
                    Uri contentUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                    String displayName = videoCursor.getString(displayNameColumn);
                    long dateModified = TimeUnit.SECONDS.toMillis(videoCursor.getLong(dateModifiedColumn));
                    long size = videoCursor.getLong(sizeColumn);
                    String absolutePath = videoCursor.getString(dataColumn);
                    ImageFile videoFile = new ImageFile(id, contentUri, displayName, dateModified, size, absolutePath);
                    if (imageFile == null || videoFile.getLastModified() > imageFile.getLastModified()) {
                        imageFile = videoFile;
                    }
                }
            } catch (Exception e) {
                Log.d("GalleryFileOperations", "Warning: latest video query failed " + Log.getStackTraceString(e));
            } finally {
                videoCursor.close();
            }
        }
        return imageFile;
    }

    public static Uri createNewImageFile(ContentResolver contentResolver, String relativePath, String newImageName) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, newImageName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, URLConnection.guessContentTypeFromName(newImageName));
        String column = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? MediaStore.MediaColumns.RELATIVE_PATH : MediaStore.MediaColumns.DATA;
        values.put(column, relativePath);
        return contentResolver.insert(MediaStore.Files.getContentUri("external"), values);
    }

    public static void deleteImageFiles(Activity activity, List<ImageFile> toDelete, ImagesDeletedCallback deletedCallback) {
        List<ImageFile> images = toDelete.stream().filter(file -> !file.isZip()).collect(Collectors.toList());
        if (images.isEmpty()) {
            deletedCallback.deleted(deleteArchiveFiles(activity, toDelete));
            return;
        }
        List<Uri> toDeleteUriList = images.stream().map(ImageFile::getFileUri).collect(Collectors.toList());
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            try {
                PendingIntent pi = MediaStore.createDeleteRequest(activity.getContentResolver(), toDeleteUriList);
                // Defer document deletion until the user accepts the image deletion too.
                PENDING_ARCHIVE_DELETIONS.put(activity, new ArrayList<>(toDelete));
                ActivityCompat.startIntentSenderForResult(activity, pi.getIntentSender(), REQUEST_PERM_DELETE, null, 0, 0, 0, null);
            } catch (IntentSender.SendIntentException | RuntimeException e) {
                PENDING_ARCHIVE_DELETIONS.remove(activity);
                e.printStackTrace();
                deletedCallback.deleted(false);
            }
        } else {
            ContentResolver contentResolver = activity.getContentResolver();
            for (ImageFile file : images) {
                try {
                    // Delete by URI directly so both image and video URIs work.
                    contentResolver.delete(file.getFileUri(), null, null);
                } catch (SecurityException e) {
                    e.printStackTrace();
                    deletedCallback.deleted(false);
                    return;
                }
            }
            deletedCallback.deleted(deleteArchiveFiles(activity, toDelete));
        }
    }

    public static boolean completeDeleteRequest(Activity activity, boolean accepted) {
        List<ImageFile> pending = PENDING_ARCHIVE_DELETIONS.remove(activity);
        return accepted && (pending == null || deleteArchiveFiles(activity, pending));
    }

    private static boolean deleteArchiveFiles(Activity activity, List<ImageFile> toDelete) {
        // ZIPs are SAF documents (or FileProvider files on older devices), not
        // images accepted by MediaStore.createDeleteRequest.
        for (ImageFile file : toDelete) {
            if (!file.isZip()) continue;
            try {
                Uri uri = file.getFileUri();
                boolean deleted;
                if ((activity.getPackageName() + ".provider").equals(uri.getAuthority())) {
                    deleted = new File(file.getAbsolutePath()).delete();
                } else {
                    deleted = android.provider.DocumentsContract.deleteDocument(activity.getContentResolver(), uri);
                }
                if (!deleted) {
                    return false;
                }
            } catch (Exception e) {
                Log.e("GalleryFileOperations", "Archive deletion failed", e);
                return false;
            }
        }
        return true;
    }

    public static class ImagesFolder {
        private String folderName;
        private ArrayList<ImageFile> imageFiles;
        private long folderId;
        private ImageFile topImage;


        public ImageFile getTopImage() {
            return topImage;
        }

        public long getFolderId() {
            return folderId;
        }
        public void setFolderId(long folderId) {
            this.folderId = folderId;
        }
        public String getFolderName() {
            return folderName;
        }
        public ArrayList<ImageFile> getAllImageFiles() {
            return imageFiles;
        }
        public void setFolderName(String name) {
            this.folderName = name;
        }
        public void setAllImageFiles(ArrayList<ImageFile> imageFiles) {
            this.imageFiles = imageFiles;
        }
    }

    public static ArrayList<ImagesFolder> FindAllFoldersWithImages(@NonNull ContentResolver contentResolver) {

        Map<String, ImagesFolder> byName = new HashMap<>();
        int column_index_data, column_bucket_name,column_bucket_id,column_id,column_date_modified,column_display_name,column_size;
        Uri uri;
        uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;

        String[] projection = {MediaStore.MediaColumns.DATA, MediaStore.Images.Media.BUCKET_DISPLAY_NAME, MediaStore.Images.Media.BUCKET_ID,MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.SIZE};

        final String orderBy = MediaStore.Images.Media.DATE_TAKEN;
        try (Cursor cursor = contentResolver.query(uri, projection, null, null, orderBy + " DESC")) {
            if (cursor != null) {
                column_index_data = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA);
                column_bucket_name = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME);
                column_bucket_id = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_ID);
                column_id = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
                column_date_modified = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED);
                column_display_name = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME);
                column_size = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE);

                while (cursor.moveToNext()) {
                    long id = cursor.getLong(column_id);
                    String displayName = cursor.getString(column_display_name);
                    Uri contentUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                    long dateModified = TimeUnit.SECONDS.toMillis(cursor.getLong(column_date_modified));
                    long size = cursor.getLong(column_size);
                    String absolutePathOfImage = cursor.getString(column_index_data);
                    long bucketId = cursor.getLong(column_bucket_id);
                    String bucketName = cursor.getString(column_bucket_name);

                    if (bucketName == null) continue;
                    ImagesFolder folder = byName.get(bucketName);
                    if (folder == null) {
                        folder = new ImagesFolder();
                        folder.folderName = bucketName;
                        folder.folderId = bucketId;
                        folder.imageFiles = new ArrayList<>();
                        byName.put(bucketName, folder);
                    }
                    folder.imageFiles.add(new ImageFile(id, contentUri, displayName, dateModified, size, absolutePathOfImage));
                }
            }
        }
        // Videos (MP4 incl. HDR) live in the same folders; merge them in.
        String[] videoProjection = {MediaStore.MediaColumns.DATA, MediaStore.Video.Media.BUCKET_DISPLAY_NAME, MediaStore.Video.Media.BUCKET_ID, MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.SIZE};
        final Cursor videoCursor = contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                videoProjection, null, null, MediaStore.Video.Media.DATE_TAKEN + " DESC");
        if (videoCursor != null) {
            try {
                int vData = videoCursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA);
                int vBucketName = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME);
                int vBucketId = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_ID);
                int vId = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID);
                int vDate = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED);
                int vName = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME);
                int vSize = videoCursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE);
                while (videoCursor.moveToNext()) {
                    long id = videoCursor.getLong(vId);
                    String displayName = videoCursor.getString(vName);
                    Uri contentUri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                    long dateModified = TimeUnit.SECONDS.toMillis(videoCursor.getLong(vDate));
                    long size = videoCursor.getLong(vSize);
                    String absolutePath = videoCursor.getString(vData);
                    long bucketId = videoCursor.getLong(vBucketId);
                    String bucketName = videoCursor.getString(vBucketName);
                    if (bucketName == null) continue;
                    ImagesFolder folder = byName.get(bucketName);
                    if (folder == null) {
                        folder = new ImagesFolder();
                        folder.folderName = bucketName;
                        folder.folderId = bucketId;
                        folder.imageFiles = new ArrayList<>();
                        byName.put(bucketName, folder);
                    }
                    folder.imageFiles.add(new ImageFile(id, contentUri, displayName, dateModified, size, absolutePath));
                }
            } catch (Exception e) {
                Log.d("GalleryFileOperations", "Warning: video query failed " + Log.getStackTraceString(e));
            } finally {
                videoCursor.close();
            }
        }
        ArrayList<ImagesFolder> folders = new ArrayList<>(byName.values());
        addBurstArchives(folders);
        //find latest image:
        folders.forEach(imagesFolder -> {
            imagesFolder.getAllImageFiles().sort(Comparator.comparingLong(value -> -value.getLastModified()));
            imagesFolder.topImage = imagesFolder.getAllImageFiles().get(0);
        });
        folders.sort(Comparator.comparing(o -> o.folderName));
        return folders;
    }

    private static void addBurstArchives(List<ImagesFolder> folders) {
        Context context = PhotonCamera.getAppContext();
        try {
            DocumentFile raw = BurstArchiveStore.getRawFolder(context, false);
            if (raw == null || !raw.isDirectory()) return;
            List<ImageFile> archives = new ArrayList<>();
            Uri rawUri = raw.getUri();
            if (DocumentsContract.isTreeUri(rawUri)) {
                // DocumentFile getters each query the provider. Read every child's metadata in one cursor.
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(rawUri,
                        DocumentsContract.getDocumentId(rawUri));
                String[] columns = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
                        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
                try (Cursor cursor = context.getContentResolver().query(children, columns, null, null, null)) {
                    while (cursor != null && cursor.moveToNext()) {
                        String name = cursor.getString(1);
                        if (!isArchive(name) || Document.MIME_TYPE_DIR.equals(cursor.getString(2))) continue;
                        Uri uri = DocumentsContract.buildDocumentUriUsingTree(rawUri, cursor.getString(0));
                        addArchive(archives, uri, name, cursor.getLong(3), cursor.getLong(4));
                    }
                }
            } else {
                for (DocumentFile file : raw.listFiles()) {
                    String name = file.getName();
                    if (!isArchive(name) || !file.isFile()) continue;
                    Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".provider",
                            new File(FileManager.sPHOTON_RAW_DIR, name));
                    addArchive(archives, uri, name, file.length(), file.lastModified());
                }
            }
            if (archives.isEmpty()) return;
            for (ImagesFolder folder : folders) {
                if ("Raw".equals(folder.folderName)) {
                    folder.imageFiles.addAll(archives);
                    return;
                }
            }
            ImagesFolder folder = new ImagesFolder();
            folder.folderName = "Raw";
            folder.folderId = FileManager.sPHOTON_RAW_DIR.getAbsolutePath().toLowerCase(Locale.ROOT).hashCode();
            folder.imageFiles = new ArrayList<>(archives);
            folders.add(folder);
        } catch (Exception e) {
            Log.e("GalleryFileOperations", "Cannot list burst archives", e);
        }
    }

    private static boolean isArchive(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    private static void addArchive(List<ImageFile> archives, Uri uri, String name, long size, long modified) {
        if (size <= 0) return;
        long id = Long.MIN_VALUE + Integer.toUnsignedLong(uri.toString().hashCode());
        archives.add(new ImageFile(id, uri, name, modified, size,
                new File(FileManager.sPHOTON_RAW_DIR, name).getAbsolutePath()));
    }
}
