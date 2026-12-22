package com.particlesdevs.photoncamera.gallery.helper;

import android.app.Application;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.gallery.files.MediaFile;
import com.particlesdevs.photoncamera.gallery.files.RawInputType;
import com.particlesdevs.photoncamera.processing.postpipeline.BurstReprocessor;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.settings.ReprocessOutput;
import com.particlesdevs.photoncamera.processing.encoder.NativeFrame;
import com.particlesdevs.photoncamera.processing.encoder.StillEncoder;
import com.particlesdevs.photoncamera.processing.postpipeline.DngReprocessor;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Activity-owned work: no Activity, Fragment, View or dialog is retained by the worker. */
public final class GalleryRawReprocessor extends AndroidViewModel {
    private static final String TAG = "GalleryRawReprocessor";
    // Native rendering is synchronous; serialize requests across gallery instances.
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final MutableLiveData<State> state = new MutableLiveData<>(new State(false, 0, 0, 0, 0, null, null, null));
    private volatile boolean cleared;
    private long lastFrameUpdate; // Worker only.
    private final RawReprocessQueue queue = new RawReprocessQueue();

    public static final class State {
        public final boolean running;
        public final int total, completed, succeeded, failed;
        /** Merge progress for the current archive only; zero total outside a merge. */
        public final int completedFrames, totalFrames;
        public final String currentName;
        /** Last successful output and last failure, retained in the final batch summary. */
        public final String savedName;
        public final Throwable failure;
        private boolean consumed;
        State(boolean running, int total, int completed, int succeeded, int failed,
              String currentName, String savedName, Throwable failure) {
            this(running, total, completed, succeeded, failed, currentName, savedName, failure, 0, 0);
        }
        private State(boolean running, int total, int completed, int succeeded, int failed,
                      String currentName, String savedName, Throwable failure, int completedFrames, int totalFrames) {
            this.completedFrames = completedFrames;
            this.totalFrames = totalFrames;
            this.running = running;
            this.total = total;
            this.completed = completed;
            this.succeeded = succeeded;
            this.failed = failed;
            this.currentName = currentName;
            this.savedName = savedName;
            this.failure = failure;
        }
        /** Main-thread, single-consumer completion event, retained while the view is stopped. */
        public boolean consumeCompletion() {
            if (running || consumed || total == 0 || completed != total) return false;
            consumed = true;
            return true;
        }
    }

    public GalleryRawReprocessor(@NonNull Application application) { super(application); }
    public LiveData<State> getState() { return state; }
    public boolean isRunning() { return queue.isRunning() || (state.getValue() != null && state.getValue().running); }

    public static boolean isRaw(MediaFile source) {
        return source != null && RawInputType.of(source.getDisplayName()) != RawInputType.OTHER;
    }

    public void start(MediaFile source) {
        start(Collections.singletonList(source));
    }

    /** Main-thread admission. Rejects empty/non-RAW selections and an already running batch. */
    public boolean start(List<MediaFile> sources) {
        if (cleared || isRunning() || sources == null) return false;
        List<RawReprocessQueue.Input> inputs = new ArrayList<>();
        for (MediaFile source : sources) {
            if (!isRaw(source)) continue;
            Uri uri = source.getFileUri();
            inputs.add(new RawReprocessQueue.Input(uri == null ? null : uri.toString(),
                    source.getDisplayName(), source.getAbsolutePath()));
        }
        int total = queue.accept(inputs);
        if (total == 0) return false;
        state.setValue(new State(true, total, 0, 0, 0, null, null, null));
        ReprocessOutput output = PreferenceKeys.getGalleryReprocessOutput();
        WORKER.execute(() -> queue.run(input -> process(input, output), progress -> main.post(() -> {
            if (!cleared) state.setValue(new State(progress.running, progress.total,
                    progress.completed, progress.succeeded, progress.failed,
                    progress.currentName, progress.savedName, progress.failure));
        })));
        return true;
    }

    private boolean onReplayProgress(int completed, int total) {
        if (cleared) return false;
        // Always check cancellation, but don't flood the main looper on long bursts.
        long now = SystemClock.uptimeMillis();
        if (total > 0 && (lastFrameUpdate == 0 || now - lastFrameUpdate >= 100 || completed == total)) {
            lastFrameUpdate = now;
            // Same worker and Handler as queue updates: these cannot overtake item start or completion.
            main.post(() -> {
                State s = state.getValue();
                if (!cleared && s != null && s.running && s.currentName != null)
                    state.setValue(new State(true, s.total, s.completed, s.succeeded, s.failed,
                            s.currentName, s.savedName, s.failure, completed, total));
            });
        }
        return true;
    }

    private static AssetFileDescriptor openCrawAsset(ContentResolver resolver, Uri uri) {
        try {
            return resolver.openAssetFileDescriptor(uri, "r");
        } catch (IOException | UnsupportedOperationException e) {
            return null; // Let the normal stream path handle providers without a file descriptor.
        }
    }

    static boolean isSeekableCraw(AssetFileDescriptor asset) {
        if (asset == null || asset.getStartOffset() != 0) return false;
        long size = asset.getParcelFileDescriptor().getStatSize();
        long length = asset.getDeclaredLength();
        if (size <= 0 || (length != AssetFileDescriptor.UNKNOWN_LENGTH && length != size)) return false;
        // Never consume the prefix from pipes. Preserve magic-based ZIP dispatch for renamed files.
        byte[] magic = new byte[4];
        try {
            return Os.pread(asset.getFileDescriptor(), magic, 0, magic.length, 0) == magic.length
                    && magic[0] == 'C' && magic[1] == 'R' && magic[2] == 'A' && magic[3] == 'W';
        } catch (ErrnoException | IOException e) {
            return false;
        }
    }

    private String process(RawReprocessQueue.Input source, ReprocessOutput output) throws IOException {
        Path staged = null;
        Path encoded = null;
        Path mergedDng = null;
        Path workDir = null;
        Uri uri = source.uri == null ? null : Uri.parse(source.uri);
        if (cleared) return null;
        RawInputType type = RawInputType.of(source.name);
        boolean burst = type.isArchive();
        boolean content = uri != null && "content".equals(uri.getScheme());
        ContentResolver resolver = getApplication().getContentResolver();
        try (AssetFileDescriptor asset = content && type == RawInputType.CRAW ? openCrawAsset(resolver, uri) : null) {
            workDir = Files.createTempDirectory(getApplication().getCacheDir().toPath(), "raw-reprocess-");
            File input;
            if (isSeekableCraw(asset)) {
                input = null; // Native borrows the descriptor until replay returns.
            } else if (content) {
                staged = workDir.resolve(burst ? "input.burst" : "input.dng");
                // Reuse the same open for pipes and subranges, including one-shot providers.
                try (InputStream in = asset != null ? asset.createInputStream() : resolver.openInputStream(uri)) {
                    if (in == null) throw new IOException("Cannot open RAW input");
                    Files.copy(in, staged);
                }
                input = staged.toFile();
            } else if (uri != null && "file".equals(uri.getScheme())) {
                input = new File(uri.getPath());
            } else if (source.path != null && !source.path.isEmpty()) {
                input = new File(source.path);
            } else {
                throw new IOException("RAW input is unavailable");
            }
            if (cleared) return null;
            // Even image-only replay reads EXIF from the staged merge. It is never published in that mode.
            if (burst) mergedDng = workDir.resolve("merged.dng");
            boolean mergeOnly = burst && output == ReprocessOutput.DNG;
            lastFrameUpdate = 0;
            try (NativeFrame frame = burst
                    ? BurstReprocessor.replay(input, input == null ? asset.getParcelFileDescriptor() : null,
                            workDir.toFile(), source.name, mergedDng.toFile(), !mergeOnly, this::onReplayProgress)
                    : DngReprocessor.render(input)) {
                if (cleared) return null;
                if (mergeOnly) return publish(mergedDng, source.path, source.name);
                boolean heic = PreferenceKeys.isHeicSave();
                encoded = workDir.resolve(heic ? "render.heic" : "render.jpg");
                File sourceDirectory = source.path != null && !source.path.isEmpty()
                        ? new File(source.path).getParentFile() : content ? null : input.getParentFile();
                ParseExif.ExifData exif = ParseExif.fromReprocessedDng(
                        burst ? mergedDng.toFile() : input, source.name, sourceDirectory);
                StillEncoder.Result result = StillEncoder.encodeStill(encoded, frame, exif, heic);
                if (!result.saved) throw new IOException("image encoding failed");
                encoded = result.file;
            }
            if (cleared) return null;
            if (burst && output == ReprocessOutput.IMAGE_DNG) {
                return BurstPairPublisher.publish(getApplication(), mergedDng, encoded, source.path, source.name);
            }
            return publish(encoded, source.path, source.name);
        } catch (IOException | RuntimeException | OutOfMemoryError | LinkageError failure) {
            if (!cleared) Log.e(TAG, "RAW reprocessing failed: " + source.name, failure);
            throw failure;
        } finally {
            // Only exact paths inside our private, freshly-created work directory are removed.
            deleteTemporary(staged);
            deleteTemporary(mergedDng);
            deleteTemporary(encoded);
            deleteTemporary(workDir);
        }
    }

    private String publish(Path encoded, String originalPath, String name) throws IOException {
        File directory = originalPath == null || originalPath.isEmpty() ? null : new File(originalPath).getParentFile();
        if (directory != null && directory.isDirectory() && directory.canWrite()) {
            try {
                Path saved = ReprocessedJpegName.publish(encoded, directory.toPath(), name);
                awaitScan(saved, mimeType(encoded));
                return saved.getFileName().toString();
            } catch (java.nio.file.AccessDeniedException | SecurityException denied) {
                // canWrite() is only advisory under scoped storage; publish a new MediaStore item instead.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw denied;
                Log.i(TAG, "Source directory is read-only to this app; using MediaStore", denied);
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return publishMediaStore(encoded, name);
        }
        File fallback = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "PhotonCamera");
        Files.createDirectories(fallback.toPath());
        Path saved = ReprocessedJpegName.publish(encoded, fallback.toPath(), name);
        awaitScan(saved, mimeType(encoded));
        return saved.getFileName().toString();
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private String publishMediaStore(Path encoded, String name) throws IOException {
        ContentResolver resolver = getApplication().getContentResolver();
        Uri collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String relativePath = Environment.DIRECTORY_DCIM + "/PhotonCamera/";
        String candidate = null;
        for (int suffix = 0; suffix < Integer.MAX_VALUE; suffix++) {
            candidate = ReprocessedJpegName.candidate(name, suffix, ReprocessedJpegName.extension(encoded));
            try (Cursor cursor = resolver.query(collection, new String[]{MediaStore.Images.Media._ID},
                    MediaStore.Images.Media.RELATIVE_PATH + "=? AND " + MediaStore.Images.Media.DISPLAY_NAME + "=?",
                    new String[]{relativePath, candidate}, null)) {
                if (cursor == null) throw new IOException("Cannot check destination filenames");
                if (!cursor.moveToFirst()) break;
            }
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, candidate);
        values.put(MediaStore.Images.Media.MIME_TYPE, mimeType(encoded));
        values.put(MediaStore.Images.Media.RELATIVE_PATH, relativePath);
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        // Insert always allocates a NEW item; MediaProvider additionally resolves races with other apps.
        Uri created = resolver.insert(collection, values);
        if (created == null) throw new IOException("Cannot create image");
        boolean published = false;
        try {
            try (OutputStream out = resolver.openOutputStream(created, "w")) {
                if (out == null) throw new IOException("Cannot write image");
                Files.copy(encoded, out);
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(created, values, null, null) != 1) throw new IOException("Cannot publish image");
            published = true;
            try (Cursor cursor = resolver.query(created, new String[]{MediaStore.Images.Media.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) candidate = cursor.getString(0);
            }
            return candidate;
        } finally {
            if (!published) resolver.delete(created, null, null);
        }
    }

    private static String mimeType(Path encoded) {
        return switch (ReprocessedJpegName.extension(encoded)) {
            case "dng" -> "image/x-adobe-dng";
            case "heic" -> "image/heic";
            default -> "image/jpeg";
        };
    }

    /** Scanner callbacks must not finish individual items as independent completion events. */
    private void awaitScan(Path saved, String mime) throws IOException {
        CountDownLatch scanned = new CountDownLatch(1);
        AtomicReference<Uri> indexedUri = new AtomicReference<>();
        try {
            MediaScannerConnection.scanFile(getApplication(), new String[]{saved.toString()},
                    new String[]{mime}, (path, uri) -> {
                        indexedUri.set(uri);
                        scanned.countDown();
                    });
        } catch (RuntimeException scannerFailure) {
            // Publication already succeeded. In particular, do not let a scanner permission
            // error trigger the scoped-storage fallback and publish the same image twice.
            Log.w(TAG, "Cannot request scan of saved image: " + saved.getFileName(), scannerFailure);
            return;
        }
        try {
            // A broken scanner must not strand the activity's queue indefinitely.
            if (!scanned.await(15, TimeUnit.SECONDS)) {
                Log.w(TAG, "Timed out indexing saved image: " + saved.getFileName());
                return; // The file is already saved; do not report a misleading encode failure.
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted indexing saved image", interrupted);
        }
        if (indexedUri.get() == null) Log.w(TAG, "Scanner did not index saved image: " + saved.getFileName());
    }

    private static void deleteTemporary(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); }
        catch (IOException e) { Log.w(TAG, "Cannot remove temporary RAW data", e); }
    }

    @Override protected void onCleared() {
        cleared = true;
        queue.stop();
        // Do not interrupt JNI: it owns resources until render returns, then try-with-resources closes them.
        super.onCleared();
    }
}
