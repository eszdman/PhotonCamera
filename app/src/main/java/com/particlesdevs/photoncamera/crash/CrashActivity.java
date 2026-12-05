package com.particlesdevs.photoncamera.crash;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.ui.camera.CameraActivity;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class CrashActivity extends Activity {
    public static final String EXTRA_REPORT = "report";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String name = getIntent().getStringExtra(EXTRA_REPORT);
        if (name == null) {
            finish();
            return;
        }
        File report = new File(CrashReports.directory(this), name);
        setContentView(R.layout.activity_crash);
        TextView details = findViewById(R.id.crash_details);
        try (Reader reader = Files.newBufferedReader(report.toPath())) {
            char[] preview = new char[8192];
            int length = reader.read(preview);
            if (length > 0) details.setText(new String(preview, 0, length));
        } catch (IOException e) {
            details.setText(R.string.crash_read_error);
        }
        findViewById(R.id.share_crash).setOnClickListener(view -> {
            view.setEnabled(false);
            new Thread(() -> {
                try {
                    Intent send = shareIntent(report);
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) {
                            startActivity(Intent.createChooser(send, getText(R.string.share_crash_logs)));
                        }
                    });
                } catch (IOException e) {
                    runOnUiThread(() -> Toast.makeText(this, R.string.crash_share_error,
                            Toast.LENGTH_LONG).show());
                } finally {
                    runOnUiThread(() -> view.setEnabled(true));
                }
            }, "ShareCrashReport").start();
        });
        findViewById(R.id.continue_camera).setOnClickListener(view -> {
            CrashReports.dismiss(report);
            startActivity(new Intent(this, CameraActivity.class));
            finish();
        });
    }

    private Intent shareIntent(File report) throws IOException {
        // Keep the granted attachment readable after the pending report is dismissed.
        File dir = new File(getCacheDir(), "shared-crashes");
        Files.createDirectories(dir.toPath());
        File[] old = dir.listFiles();
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7);
        if (old != null) {
            for (File file : old) {
                if (file.lastModified() < cutoff) file.delete();
            }
        }
        File trace = CrashReports.tombstone(report);
        String type = "text/plain";
        File attachment = new File(dir, report.getName());
        if (trace.isFile()) {
            type = "application/zip";
            attachment = new File(dir, report.getName().replace(".txt", ".zip"));
            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(attachment.toPath()))) {
                zip.putNextEntry(new ZipEntry(report.getName()));
                Files.copy(report.toPath(), zip);
                zip.putNextEntry(new ZipEntry("tombstone.pb"));
                Files.copy(trace.toPath(), zip);
            }
        } else {
            Files.copy(report.toPath(), attachment.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".provider", attachment);
        Intent send = new Intent(Intent.ACTION_SEND).setType(type)
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newRawUri(attachment.getName(), uri));
        return send;
    }
}
