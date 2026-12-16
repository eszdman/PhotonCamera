package com.particlesdevs.photoncamera.gallery.ui;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.View;
import android.widget.Button;

import androidx.core.content.FileProvider;
import androidx.lifecycle.ViewModelProvider;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.helper.CrawImportViewModel;
import com.particlesdevs.photoncamera.util.CrawWriter;

import org.junit.Test;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class CrawImportIntentTest {
    private final Context context = ApplicationProvider.getApplicationContext();
    private final Uri opaque = Uri.parse("content://example.documents/document/724");

    @Test public void openAndShareHaveDistinctChooserLabels() {
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(opaque, "application/octet-stream");
        assertEquals(opaque, CrawImportActivity.source(view));
        assertHandler(view, R.string.gallery_open_craw);
        assertHandler(new Intent(Intent.ACTION_VIEW, Uri.parse("file:///sdcard/Download/a.b.CRAW")),
                R.string.gallery_open_craw);
        Intent send = new Intent(Intent.ACTION_SEND).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_STREAM, opaque);
        assertEquals(opaque, CrawImportActivity.source(send));
        assertHandler(send, R.string.gallery_import_craw);
        send.removeExtra(Intent.EXTRA_STREAM);
        send.setClipData(ClipData.newRawUri("CRAW", opaque));
        assertEquals(opaque, CrawImportActivity.source(send));
        assertHandler(send.setType("application/x-craw"), R.string.gallery_import_craw);
    }

    @Test public void previewWaitsForConfirmationAcrossRecreation() throws Exception {
        File file = File.createTempFile("shared", ".craw", context.getCacheDir());
        try {
            try (var fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY);
                 var writer = CrawWriter.open(fd, "{}", 0, 0)) {
                writer.writeRaw16Frame(ByteBuffer.allocateDirect(32 * 16 * 2), 32, 16, 0, 0, "{}",
                        new CrawWriter.Preview(0, 1023, null, new float[]{1, 1, 1}, null), 10);
            }
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".provider", file);
            Intent open = new Intent(context, CrawImportActivity.class).setAction(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/octet-stream").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try (ActivityScenario<CrawImportActivity> scenario = ActivityScenario.launch(open)) {
                var result = new CompletableFuture<CrawImportViewModel.Stage>();
                scenario.onActivity(activity -> new ViewModelProvider(activity).get(CrawImportViewModel.class)
                        .stage().observe(activity, result::complete));
                assertEquals(CrawImportViewModel.Stage.READY, result.get(5, TimeUnit.SECONDS));
                scenario.recreate();
                scenario.onActivity(activity -> {
                    assertEquals(View.VISIBLE, activity.findViewById(R.id.archive_preview).getVisibility());
                    Button button = activity.findViewById(R.id.craw_import);
                    assertEquals(View.VISIBLE, button.getVisibility());
                    assertTrue(button.isEnabled());
                    assertEquals(activity.getString(R.string.gallery_import_craw), button.getText().toString());
                });
            }
        } finally {
            assertTrue(file.delete());
        }
    }

    @Test public void doesNotClaimOrdinaryDocumentsOrPhotos() {
        assertHandler(new Intent(Intent.ACTION_VIEW).setDataAndType(opaque, "application/pdf"), 0);
        assertHandler(new Intent(Intent.ACTION_VIEW).setDataAndType(opaque, "image/jpeg"), 0);
        assertHandler(new Intent(Intent.ACTION_SEND).setType("text/plain"), 0);
        assertNull(CrawImportActivity.source(new Intent(Intent.ACTION_SEND)));
        assertNull(CrawImportActivity.source(new Intent(Intent.ACTION_SEND_MULTIPLE).setData(opaque)));
    }

    private void assertHandler(Intent intent, int label) {
        PackageManager pm = context.getPackageManager();
        int matches = 0;
        for (var match : pm.queryIntentActivities(intent.setPackage(context.getPackageName()),
                PackageManager.MATCH_DEFAULT_ONLY)) {
            var info = match.activityInfo;
            if (!CrawImportActivity.class.getName().equals(info.targetActivity == null ? info.name : info.targetActivity)) continue;
            matches++;
            assertTrue(info.exported);
            assertEquals(label, info.labelRes);
        }
        assertEquals(label == 0 ? 0 : 1, matches);
    }
}
