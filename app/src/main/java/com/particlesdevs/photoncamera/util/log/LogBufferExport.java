package com.particlesdevs.photoncamera.util.log;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.annotation.WorkerThread;
import androidx.core.content.FileProvider;

import com.particlesdevs.photoncamera.util.Log;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

public final class LogBufferExport {
    private LogBufferExport() {}

    @WorkerThread
    public static Intent createShareIntent(Context context) throws IOException {
        File dir = new File(context.getCacheDir(), "shared-logs");
        Files.createDirectories(dir.toPath());
        // Receivers may open an earlier attachment after the chooser has closed.
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
        File[] old = dir.listFiles();
        if (old != null) {
            for (File file : old) {
                if (file.lastModified() < cutoff) file.delete();
            }
        }

        File file = File.createTempFile("PhotonCamera-log-", ".txt", dir);
        try {
            try (BufferedWriter out = Files.newBufferedWriter(file.toPath())) {
                Log.writeLogBuffer(out);
            }
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".provider", file);
            Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(file.getName(), uri));
            return send;
        } catch (IOException | RuntimeException e) {
            file.delete();
            throw e;
        }
    }
}
