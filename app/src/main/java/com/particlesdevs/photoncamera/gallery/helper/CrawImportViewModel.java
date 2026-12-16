package com.particlesdevs.photoncamera.gallery.helper;

import android.app.Application;
import android.content.ContentResolver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.util.Log;

import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.particlesdevs.photoncamera.util.BurstArchiveStore;
import com.particlesdevs.photoncamera.util.CrawImport;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One user-confirmed import per preview, retained across activity recreation. */
public final class CrawImportViewModel extends AndroidViewModel {
    public enum Stage { READY, COPYING, SAVED, FAILED, UNREADABLE }
    public record Preview(String name, long size, Bitmap image) {}
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final MutableLiveData<Stage> stage = new MutableLiveData<>();
    private Uri source;
    private Preview preview;

    public CrawImportViewModel(Application application) { super(application); }
    public LiveData<Stage> stage() { return stage; }
    public Preview preview() { return preview; }

    public void open(Uri uri) {
        if (source != null) return;
        source = uri;
        worker.execute(() -> {
            try {
                preview = readPreview(uri);
                stage.postValue(Stage.READY);
            } catch (IOException | RuntimeException e) {
                Log.w("CrawImport", "Cannot preview CRAW", e);
                stage.postValue(Stage.UNREADABLE);
            }
        });
    }

    private Preview readPreview(Uri uri) throws IOException {
        ContentResolver resolver = getApplication().getContentResolver();
        String name = uri.getLastPathSegment();
        long size = 0;
        if (ContentResolver.SCHEME_FILE.equals(uri.getScheme())) {
            // Never accept private app paths through an exported activity.
            File file = new File(uri.getPath()).getCanonicalFile();
            String root = Environment.getExternalStorageDirectory().getCanonicalPath() + "/";
            if (!file.getPath().startsWith(root) || !file.isFile()) throw new IOException("Not a public file");
            size = file.length();
        } else if (ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            String[] columns = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            try (Cursor cursor = resolver.query(uri, columns, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int title = cursor.getColumnIndex(columns[0]), length = cursor.getColumnIndex(columns[1]);
                    if (title >= 0 && !cursor.isNull(title)) name = cursor.getString(title);
                    if (length >= 0) size = cursor.getLong(length);
                }
            } catch (RuntimeException ignored) { /* Some stream providers have no metadata. */ }
        } else throw new IOException("Unsupported URI");
        if (name == null || name.isEmpty()) name = "Imported.craw";
        try (var stream = resolver.openInputStream(uri)) {
            if (stream == null) throw new IOException("Cannot open CRAW");
            var input = new BufferedInputStream(stream);
            CrawImport.checkPrefix(input);
            Bitmap image = null;
            try {
                image = CrawPreview.read(input);
            } catch (IOException ignored) { /* THMB is optional. */ }
            return new Preview(name, size, image);
        }
    }

    public void save() {
        if (stage.getValue() != Stage.READY && stage.getValue() != Stage.FAILED) return;
        stage.setValue(Stage.COPYING);
        worker.execute(() -> {
            try {
                BurstArchiveStore.importCraw(getApplication(), source, preview.name());
                stage.postValue(Stage.SAVED);
            } catch (IOException | RuntimeException e) {
                Log.w("CrawImport", "Cannot import CRAW", e);
                stage.postValue(Stage.FAILED);
            }
        });
    }

    @Override protected void onCleared() { worker.shutdownNow(); }
}
