package com.particlesdevs.photoncamera.ui.camera.viewmodel;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import com.particlesdevs.photoncamera.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.AndroidViewModel;

import com.bumptech.glide.Glide;
import com.bumptech.glide.request.target.CustomTarget;
import com.bumptech.glide.request.transition.Transition;
import com.particlesdevs.photoncamera.gallery.files.GalleryFileOperations;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.viewmodel.GalleryExif;
import com.particlesdevs.photoncamera.ui.camera.CustomOrientationEventListener;
import com.particlesdevs.photoncamera.ui.camera.model.CameraFragmentModel;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Class get used to update the Models binded to the ui
 * it should not contain any ref to ui
 */
public class CameraFragmentViewModel extends AndroidViewModel {

    private static final String TAG = CameraFragmentViewModel.class.getSimpleName();
    //Model binded to the ui
    private final CameraFragmentModel cameraFragmentModel;
    private Uri galleryThumbUri;
    private String galleryThumbName;
    private CompletableFuture<String> galleryThumbCaption;
    private final ExecutorService thumbnailMetadata = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger thumbnailGeneration = new AtomicInteger();
    //listen to device orientation changes
    private CustomOrientationEventListener mCustomOrientationEventListener;


    public CameraFragmentViewModel(@NonNull Application application) {
        super(application);
        cameraFragmentModel = new CameraFragmentModel();
        initOrientationEventListener();
    }

    public CameraFragmentModel getCameraFragmentModel() {
        return cameraFragmentModel;
    }

    public void onResume() {
        mCustomOrientationEventListener.enable();
        cameraFragmentModel.setSettingsBarVisibility(false);
    }

    public void onPause() {
        mCustomOrientationEventListener.disable();
    }

    private void initOrientationEventListener() {
        final int RotationDur = 350;
        final int Rotation90 = 2;
        final int Rotation180 = 3;
        final int Rotation270 = 4;
        mCustomOrientationEventListener = new CustomOrientationEventListener(getApplication()) {
            @Override
            public void onSimpleOrientationChanged(int orientation) {
                int rot = 0;
                switch (orientation) {
                    case Rotation90:
                        rot = -90;
                        //rotate as left on top
                        break;
                    case Rotation270:
                        //rotate as right on top
                        rot = 90;
                        break;
                    case Rotation180:
                        //rotate as upside down
                        rot = 180;
                        break;
                }
                Log.d(TAG, "onSimpleOrientationChanged" + rot);
                cameraFragmentModel.setDuration(RotationDur);
                cameraFragmentModel.setOrientation(rot);

                //mCameraUIView.rotateViews(rot, RotationDur);
                //PhotonCamera.getManualMode().rotate(rot, RotationDur);
            }
        };
    }
    public void updateGalleryThumb(@Nullable Uri uri) {
        int generation = thumbnailGeneration.incrementAndGet();
        Uri lastImageUri = uri;
        String displayName = uri != null && "file".equals(uri.getScheme()) ? uri.getLastPathSegment() : null;
        if (lastImageUri == null) {
            ImageFile lastImage = GalleryFileOperations.fetchLatestImage(getApplication().getContentResolver());
            if (lastImage != null) {
                lastImageUri = lastImage.getFileUri();
                displayName = lastImage.getDisplayName();
            }
        }
        if (lastImageUri != null) {
            Uri displayedUri = lastImageUri;
            String name = displayName;
            CompletableFuture<String> caption = CompletableFuture.supplyAsync(() -> {
                if (name == null || thumbnailGeneration.get() != generation) return name;
                GalleryExif exif = GalleryExif.read(getApplication().getContentResolver(), displayedUri, null);
                return exif == null ? name : exif.caption(name);
            }, thumbnailMetadata);
            // A Glide memory-cache hit can call the target inline in into().
            mainHandler.post(() -> {
                if (thumbnailGeneration.get() != generation) return;
                Glide.with(getApplication())
                    .asBitmap()
                    .load(displayedUri)
                    .override(200)
                    .into(new CustomTarget<Bitmap>() {
                        @Override
                        public void onResourceReady(@NonNull Bitmap resource, @Nullable Transition<? super Bitmap> transition) {
                            if (thumbnailGeneration.get() != generation) return;
                            galleryThumbUri = displayedUri;
                            galleryThumbName = name;
                            galleryThumbCaption = caption;
                            cameraFragmentModel.setBitmap(resource);
                        }

                        @Override
                        public void onLoadCleared(@Nullable Drawable placeholder) {

                        }
                    });
            });
        }
    }

    /**
     * Clears the gallery-button thumbnail so no pre-lock photo is visible while
     * the device is locked. The next {@link #updateGalleryThumb} call repopulates it
     * (history query after unlock, or explicit session-capture Uri while locked).
     */
    public void clearGalleryThumb() {
        thumbnailGeneration.incrementAndGet();
        galleryThumbUri = null;
        galleryThumbName = null;
        galleryThumbCaption = null;
        cameraFragmentModel.setBitmap(null);
    }

    public Uri getGalleryThumbUri() {
        return galleryThumbUri;
    }

    @Nullable
    public String getGalleryThumbCaption() {
        return galleryThumbCaption == null ? null : galleryThumbCaption.getNow(galleryThumbName);
    }

    public void setScreenAspectRatio(float aspectRatio){
        cameraFragmentModel.setScreenAspectRatio(aspectRatio);
    }

    public void setZoomRatio(float zoomRatio) {
        cameraFragmentModel.setZoomRatio(zoomRatio);
    }

    public void setZoomOffNative(boolean offNative) {
        cameraFragmentModel.setZoomOffNative(offNative);
    }

    public float getZoomRatio() {
        return cameraFragmentModel.getZoomRatio();
    }

    public boolean isSettingsBarVisible() {
        return cameraFragmentModel.isSettingsBarVisibility();
    }

    public void setSettingsBarVisible(boolean visible) {
        cameraFragmentModel.setSettingsBarVisibility(visible);
    }

    @Override
    protected void onCleared() {
        thumbnailGeneration.incrementAndGet();
        thumbnailMetadata.shutdownNow();
        super.onCleared();
    }
}
