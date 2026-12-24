package com.particlesdevs.photoncamera.gallery.ui.fragments;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PointF;
import android.net.Uri;
import android.os.Process;
import android.os.*;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;
import android.widget.ToggleButton;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentTransaction;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.control.Vibration;
import com.particlesdevs.photoncamera.databinding.FragmentGalleryImageCompareBinding;
import com.particlesdevs.photoncamera.gallery.compare.SSIVListener;
import com.particlesdevs.photoncamera.gallery.compare.ScaleAndPan;
import com.particlesdevs.photoncamera.gallery.views.CustomSSIV;
import com.particlesdevs.photoncamera.ui.widget.FabPressSpring;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLConnection;
import java.nio.file.Files;

import static com.particlesdevs.photoncamera.gallery.helper.Constants.*;

/**
 * Created by Vibhor Srivastava on 09-Jan-2021
 */
public class ImageCompareFragment extends Fragment {
    private boolean toSync = true;
    private final SSIVListenerImpl ssivListener = new SSIVListenerImpl();
    private final ImageViewerFragment fragment1 = new ImageViewerFragment();
    private final ImageViewerFragment fragment2 = new ImageViewerFragment();
    private File imagesDir;
    private FragmentGalleryImageCompareBinding binding;
    private Context mContext;
    private final Handler shareHandler = new Handler(Looper.getMainLooper(), msg -> {
        if (msg.obj instanceof Uri) shareUri((Uri) msg.obj);
        hideButtons(false);
        return true;
    });

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setRetainInstance(true);
        this.mContext = getContext();
        createDir();
    }

    private void createDir() {
        this.imagesDir = new File(mContext.getCacheDir(), "images");
        this.imagesDir.mkdirs();
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_gallery_image_compare, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        FabPressSpring.attach(binding.screenShareButton);
        Bundle b = getArguments();
        if (b != null) {
            toSync = true;
            binding.setOnSyncClick(this::onSyncClick);
            binding.setOnShare(this::onShareClick);
            FragmentTransaction trans = getChildFragmentManager().beginTransaction();

            Bundle b1 = new Bundle();
            b1.putString(MODE_KEY, COMPARE);
            b1.putInt(IMAGE_POSITION_KEY, b.getInt(IMAGE1_KEY));
            fragment1.setArguments(b1);
            fragment1.setSsivListener(ssivListener);
            trans.add(R.id.image_container1, fragment1, "image_container1");

            Bundle b2 = new Bundle();
            b2.putString(MODE_KEY, COMPARE);
            b2.putInt(IMAGE_POSITION_KEY, b.getInt(IMAGE2_KEY));
            fragment2.setArguments(b2);
            fragment2.setSsivListener(ssivListener);
            trans.add(R.id.image_container2, fragment2, "image_container2");

            trans.commit();
        }
    }

    private void onSyncClick(View view) {
        toSync = ((ToggleButton) view).isChecked();
        Vibration vibration = PhotonCamera.getVibration();
        if (vibration != null) vibration.toggle(toSync);
        if (toSync) ssivListener.syncNow();
    }

    private void onShareClick(View view) {
        Vibration vibration = PhotonCamera.getVibration();
        if (vibration != null) vibration.confirm();
        hideButtons(true);
        HandlerThread bmpThread = new HandlerThread("ScreenshotThread", Process.THREAD_PRIORITY_BACKGROUND);
        bmpThread.start();
        new Handler(bmpThread.getLooper()).post(() -> shareHandler.obtainMessage(0, saveBitmap(screenShot(binding.getRoot()))).sendToTarget());
        bmpThread.quitSafely();
    }

    private void shareUri(Uri uri) {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.putExtra(Intent.EXTRA_STREAM, uri);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setType(URLConnection.guessContentTypeFromName(uri.toString()));
        intent.setClipData(ClipData.newUri(mContext.getContentResolver(), "", uri));
        startActivity(Intent.createChooser(intent, null));
    }

    private void hideButtons(boolean toHide) {
        if (binding != null) binding.setHideButtons(toHide);
    }

    private Uri saveBitmap(Bitmap bitmap) {
        Uri uri = null;
        try {
            File file = new File(imagesDir, "compare_screenshot.jpg");
            OutputStream stream = Files.newOutputStream(file.toPath());
            bitmap.compress(Bitmap.CompressFormat.JPEG, 100, stream);
            stream.flush();
            stream.close();
            uri = FileProvider.getUriForFile(mContext, mContext.getPackageName() + ".provider", file);
        } catch (IOException | NullPointerException e) {
            e.printStackTrace();
            Toast.makeText(mContext, R.string.gallery_compare_save_failed, Toast.LENGTH_SHORT).show();
        }
        return uri;
    }

    private Bitmap screenShot(View view) {
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        view.draw(canvas);
        return bitmap;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        getParentFragmentManager().beginTransaction().remove(fragment1).remove(fragment2).commitAllowingStateLoss();
        binding = null;
    }

    private class SSIVListenerImpl extends SSIVListener {
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private final Runnable syncRunnable = this::syncPanes;
        private ScaleAndPan.Alignment alignment = ScaleAndPan.Alignment.MATCH;
        private boolean firstIsMaster = true;

        @Override
        public void onScaleChanged(float newScale, int origin) {
            scheduleSync();
        }

        @Override
        public void onCenterChanged(PointF newCenter, int origin) {
            scheduleSync();
        }

        @Override
        public void onTouched(int id) {
            CustomSSIV first = fragment1.getCurrentSSIV();
            CustomSSIV second = fragment2.getCurrentSSIV();
            if (first != null && first.getId() == id) firstIsMaster = true;
            else if (second != null && second.getId() == id) firstIsMaster = false;
        }

        @Override
        public void onImageReady() {
            // A late load or decoder swap must catch up without changing the alignment.
            scheduleSync();
        }

        @Override
        public void onPageSwitched() {
            alignment = ScaleAndPan.Alignment.MATCH;
            scheduleSync();
        }

        /** Keep the alignment the user chose with sync off, in either direction. */
        public void syncNow() {
            alignment = ScaleAndPan.Alignment.between(ScaleAndPan.capture(fragment1.getCurrentSSIV()),
                    ScaleAndPan.capture(fragment2.getCurrentSSIV()));
            fragment1.updateScaleText();
            fragment2.updateScaleText();
        }

        private void scheduleSync() {
            mainHandler.removeCallbacks(syncRunnable);
            mainHandler.post(syncRunnable);
        }

        private void syncPanes() {
            ImageViewerFragment source = firstIsMaster ? fragment1 : fragment2;
            ImageViewerFragment target = firstIsMaster ? fragment2 : fragment1;
            source.updateScaleText();
            float zoom = toSync ? alignment.sync(source.getCurrentSSIV(), target.getCurrentSSIV(), firstIsMaster) : 0f;
            if (zoom > 0f) target.updateScaleText(zoom);
            else target.updateScaleText();
        }
    }
}
