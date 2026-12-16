package com.particlesdevs.photoncamera.gallery.ui;

import android.Manifest;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.IntentCompat;
import androidx.lifecycle.ViewModelProvider;

import com.anggrayudi.storage.contract.RequestStorageAccessContract;
import com.anggrayudi.storage.contract.RequestStorageAccessResult;
import com.anggrayudi.storage.file.StorageType;
import com.davemorrissey.labs.subscaleview.ImageSource;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.app.base.BaseActivity;
import com.particlesdevs.photoncamera.gallery.helper.CrawImportViewModel;
import com.particlesdevs.photoncamera.gallery.helper.CrawImportViewModel.Stage;
import com.particlesdevs.photoncamera.gallery.views.CustomSSIV;
import com.particlesdevs.photoncamera.util.SecureCameraHelper;
import com.particlesdevs.photoncamera.util.SimpleStorageHelper;
import com.particlesdevs.photoncamera.util.SystemBarsHelper;

/** Preview the granted URI in isolation: no library lookup or destructive actions on the original. */
public final class CrawImportActivity extends BaseActivity {
    private CrawImportViewModel model;
    private ActivityResultLauncher<RequestStorageAccessContract.Options> folderPicker;
    private final ActivityResultLauncher<String> legacyPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), this::onAccessResult);
    private boolean previewBound;

    static Uri source(Intent intent) {
        if (Intent.ACTION_VIEW.equals(intent.getAction())) return intent.getData();
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return null;
        Uri stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri.class);
        if (stream != null) return stream;
        ClipData clip = intent.getClipData();
        return clip != null && clip.getItemCount() == 1 ? clip.getItemAt(0).getUri() : null;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (SecureCameraHelper.isDeviceLocked(this)) {
            Toast.makeText(this, R.string.secure_camera_gallery_locked, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        setContentView(R.layout.activity_craw_import);
        SystemBarsHelper.applyCameraBars(this);
        SystemBarsHelper.padBottomForNavBar(findViewById(R.id.craw_import_root));
        SystemBarsHelper.padTopForStatusBar(findViewById(R.id.craw_header));
        findViewById(R.id.craw_close).setOnClickListener(v -> finish());
        folderPicker = registerForActivityResult(new RequestStorageAccessContract(this,
                StorageType.EXTERNAL, SimpleStorageHelper.DCIM_BASE_PATH), result -> {
            boolean granted = result instanceof RequestStorageAccessResult.RootPathPermissionGranted;
            if (granted) SimpleStorageHelper.updateFileManagerPaths(this);
            onAccessResult(granted);
        });
        model = new ViewModelProvider(this).get(CrawImportViewModel.class);
        Uri uri = source(getIntent());
        if (uri == null) {
            render(Stage.UNREADABLE);
            return;
        }
        model.stage().observe(this, this::render);
        model.open(uri);
    }

    private void importFile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!SimpleStorageHelper.hasStorageAccess(this)) {
                Toast.makeText(this, R.string.craw_import_access, Toast.LENGTH_LONG).show();
                folderPicker.launch(new RequestStorageAccessContract.Options(SimpleStorageHelper.createDcimInitialPath(this)));
                return;
            }
        } else if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            legacyPermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            return;
        }
        model.save();
    }

    private void onAccessResult(boolean granted) {
        if (granted) model.save();
        else Toast.makeText(this, R.string.craw_import_access, Toast.LENGTH_LONG).show();
    }

    private void render(Stage stage) {
        TextView description = findViewById(R.id.archive_description);
        findViewById(R.id.craw_progress).setVisibility(stage == Stage.COPYING ? View.VISIBLE : View.GONE);
        if (stage == Stage.UNREADABLE) {
            description.setText(R.string.craw_open_failed);
            return;
        }
        if (!previewBound) {
            previewBound = true;
            var preview = model.preview();
            ((TextView) findViewById(R.id.craw_name)).setText(preview.name());
            if (preview.size() > 0) ((TextView) findViewById(R.id.craw_size))
                    .setText(Formatter.formatFileSize(this, preview.size()));
            if (preview.image() == null) description.setText(R.string.craw_preview_missing);
            else {
                description.setVisibility(View.GONE);
                CustomSSIV image = findViewById(R.id.archive_preview);
                image.setContentDescription(preview.name());
                image.setVisibility(View.VISIBLE);
                image.setImage(ImageSource.cachedBitmap(preview.image()));
            }
        }
        TextView status = findViewById(R.id.craw_status);
        if (stage == Stage.SAVED) status.setText(R.string.craw_import_saved);
        else if (stage == Stage.FAILED) status.setText(R.string.craw_import_failed);
        else status.setText(null);
        Button button = findViewById(R.id.craw_import);
        button.setVisibility(View.VISIBLE);
        button.setEnabled(stage != Stage.COPYING);
        if (stage == Stage.SAVED) {
            button.setText(R.string.gallery_open_craw);
            button.setOnClickListener(v -> {
                startActivity(new Intent(this, GalleryActivity.class).setAction(Intent.ACTION_MAIN));
                finish();
            });
        } else {
            button.setText(stage == Stage.COPYING ? R.string.craw_importing : R.string.gallery_import_craw);
            button.setOnClickListener(v -> importFile());
        }
    }
}
