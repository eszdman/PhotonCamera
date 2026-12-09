package com.particlesdevs.photoncamera.gallery.ui;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.navigation.NavController;
import androidx.navigation.fragment.NavHostFragment;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.app.base.BaseActivity;
import com.particlesdevs.photoncamera.databinding.ActivityGalleryBinding;
import com.particlesdevs.photoncamera.gallery.files.GalleryFileOperations;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.helper.Constants;
import com.particlesdevs.photoncamera.gallery.helper.GalleryRawReprocessor;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.ui.fragments.ImageLibraryFragment;
import com.particlesdevs.photoncamera.gallery.ui.fragments.ImageViewerFragment;
import com.particlesdevs.photoncamera.gallery.viewmodel.GalleryViewModel;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.util.SecureCameraHelper;
import com.particlesdevs.photoncamera.util.SystemBarsHelper;

import java.util.ArrayList;
import java.util.List;

public class GalleryActivity extends BaseActivity {
    private ActivityGalleryBinding activityGalleryBinding;
    private GalleryViewModel viewModel;

    private boolean externalUsage = false;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Defense-in-depth: never expose the library over the keyguard. The secure
        // camera flow launches us only after credential confirmation (EXTRA_UNLOCKED_JUST_NOW).
        if (SecureCameraHelper.isDeviceLocked(this)
                && !getIntent().getBooleanExtra(SecureCameraHelper.EXTRA_UNLOCKED_JUST_NOW, false)) {
            Toast.makeText(this, getString(R.string.secure_camera_gallery_locked),
                    Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        // Hide system UI immediately to prevent flickering
        hideSystemUI();
        
        Intent intent = getIntent();
        Bundle extras = intent.getExtras();
        if (extras != null) {
            Object fragment = getIntent().getExtras().get("CameraFragment");
            externalUsage = fragment == null;
        } else {
            externalUsage = true;
        }

        getDelegate().setLocalNightMode(PreferenceKeys.getThemeValue());
        viewModel = new ViewModelProvider(this).get(GalleryViewModel.class);
        String action = intent.getAction();
        boolean openExternalImage = (Intent.ACTION_VIEW.equals(action) || Constants.ACTION_REVIEW.equals(action))
                && intent.getData() != null;
        if (!openExternalImage) viewModel.loadInitialMedia();
        activityGalleryBinding = DataBindingUtil.setContentView(this, R.layout.activity_gallery);
        NavHostFragment galleryHost = (NavHostFragment) getSupportFragmentManager()
                .findFragmentById(R.id.gallery_navigation_host);
        if (galleryHost != null) {
            NavController controller = galleryHost.getNavController();
            if (!openExternalImage && controller.getCurrentDestination() == null) {
                androidx.navigation.NavGraph graph = controller.getNavInflater().inflate(R.navigation.gallery_nav_graph);
                graph.setStartDestination(com.particlesdevs.photoncamera.gallery.helper.GalleryNavigation.initialDestination(action));
                controller.setGraph(graph);
            }
            galleryHost.getNavController().addOnDestinationChangedListener(
                    (nav, destination, arguments) -> hideSystemUI());
        }
        new ViewModelProvider(this).get(GalleryRawReprocessor.class).getState().observe(this, this::onRawQueueState);
        if (openExternalImage) handleExternalViewIntent(intent.getData());
        if (galleryHost != null && galleryHost.getNavController().getCurrentDestination() == null) {
            galleryHost.getNavController().setGraph(R.navigation.gallery_nav_graph);
        }
    }
    
    private void onRawQueueState(GalleryRawReprocessor.State state) {
        activityGalleryBinding.rawQueueProgressContainer.setVisibility(
                state.running ? android.view.View.VISIBLE : android.view.View.GONE);
        if (state.running) {
            String progress = getString(R.string.gallery_reprocess_queue_progress,
                    Math.min(state.completed + 1, state.total), state.total);
            activityGalleryBinding.rawQueueProgressTitle.setText(progress);
            activityGalleryBinding.rawQueueCurrentFile.setText(state.currentName);
            activityGalleryBinding.rawQueueProgress.setMax(state.total);
            activityGalleryBinding.rawQueueProgress.setProgressCompat(state.completed, true);
            activityGalleryBinding.rawQueueProgress.setContentDescription(progress);
        }
        if (!state.consumeCompletion()) return;
        if (state.total == 1) {
            Toast.makeText(this, state.succeeded == 1
                    ? getString(R.string.gallery_reprocess_saved, state.savedName)
                    : getString(R.string.gallery_reprocess_failed), Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, getString(R.string.gallery_reprocess_queue_result,
                    state.succeeded, state.failed), Toast.LENGTH_LONG).show();
        }
        // Partial success must also refresh the gallery, even if the last input failed.
        if (state.succeeded > 0) viewModel.refreshAfterReprocessing();
    }

    /**
     * Handle VIEW intent from external apps (like HedgeCam2)
     * Loads all gallery images but starts viewing at the selected image
     */
    private void handleExternalViewIntent(Uri uri) {
        try {
            // Load all media from the gallery first
            viewModel.fetchAllMedia();
            
            // Create an ImageFile from the external URI
            ImageFile externalImageFile = createImageFileFromUri(uri);
            
            // Get all images from the gallery
            GalleryItem allImagesFolder = viewModel.getAllSelectedImageFolder().getValue();
            
            int initialPosition = 0;
            
            if (allImagesFolder != null && !allImagesFolder.getFiles().isEmpty()) {
                List<GalleryItem> allImages = allImagesFolder.getFiles();
                
                // Try to find the external image in the existing gallery
                // Match by URI, absolute path, or display name
                int foundPosition = -1;
                String externalPath = uri.getPath();
                String externalDisplayName = externalImageFile.getDisplayName();
                
                for (int i = 0; i < allImages.size(); i++) {
                    GalleryItem item = allImages.get(i);
                    if (item.getFile() != null) {
                        // Try to match by URI (most reliable for content:// URIs)
                        if (uri.equals(item.getFile().getFileUri())) {
                            foundPosition = i;
                            break;
                        }
                        // Try to match by absolute path (for file:// URIs)
                        if (externalPath != null && item.getFile().getAbsolutePath() != null 
                                && externalPath.equals(item.getFile().getAbsolutePath())) {
                            foundPosition = i;
                            break;
                        }
                        // Try to match by display name and size as last resort
                        if (externalDisplayName != null && externalDisplayName.equals(item.getFile().getDisplayName())
                                && externalImageFile.getSize() == item.getFile().getSize()) {
                            foundPosition = i;
                            break;
                        }
                    }
                }
                
                if (foundPosition >= 0) {
                    // Image found in gallery, use its position
                    initialPosition = foundPosition;
                } else {
                    // Image not in gallery, add it at the beginning
                    GalleryItem externalGalleryItem = new GalleryItem(externalImageFile);
                    allImages.add(0, externalGalleryItem);
                    initialPosition = 0;
                }
                
                // Set the current folder images
                viewModel.setCurrentFolderImages(allImagesFolder);
            } else {
                // No gallery images found, create a single-item list with just the external image
                GalleryItem externalGalleryItem = new GalleryItem(externalImageFile);
                List<GalleryItem> singleItemList = new ArrayList<>();
                singleItemList.add(externalGalleryItem);
                viewModel.getCurrentFolderImages().setValue(singleItemList);
            }
            
            // Set up the navigation graph with initial arguments for the start destination
            // This avoids creating a duplicate back stack entry
            NavHostFragment navHostFragment = (NavHostFragment) getSupportFragmentManager()
                    .findFragmentById(R.id.gallery_navigation_host);
            if (navHostFragment != null) {
                NavController navController = navHostFragment.getNavController();
                Bundle bundle = new Bundle();
                bundle.putInt(Constants.IMAGE_POSITION_KEY, initialPosition);
                bundle.putString(Constants.EXTERNAL_URI_KEY, uri.toString());
                
                // Set the graph with default arguments instead of navigating
                // Since imageViewerFragment is the start destination, this prevents duplicate back stack entries
                navController.setGraph(R.navigation.gallery_nav_graph, bundle);
            }
        } catch (Exception e) {
            e.printStackTrace();
            // Fallback to normal gallery mode if something goes wrong
            viewModel.fetchAllMedia();
            viewModel.setCurrentFolderImages(viewModel.getAllSelectedImageFolder().getValue());
        }
    }
    
    /**
     * Creates an ImageFile object from a URI
     * Extracts file information like name, size, etc. from the URI
     */
    private ImageFile createImageFileFromUri(Uri uri) {
        String displayName = "Unknown";
        long size = 0;
        long lastModified = System.currentTimeMillis();
        
        // Try to get file information from the ContentResolver
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE);
                
                if (nameIndex != -1) {
                    displayName = cursor.getString(nameIndex);
                }
                if (sizeIndex != -1) {
                    size = cursor.getLong(sizeIndex);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        
        // Create and return the ImageFile
        // Use a negative ID to indicate this is an external file
        return new ImageFile(-1, uri, displayName, lastModified, size, uri.toString());
    }

    /*public void onBackArrowClicked(View view) {
        NavHostFragment navHostFragment = (NavHostFragment) getSupportFragmentManager().findFragmentById(R.id.gallery_navigation_host);
        NavController navController = navHostFragment.getNavController();
        navController.navigateUp();
    }*/

    @Override
    protected void onResume() {
        super.onResume();
        // Apply hideSystemUI in onResume to prevent flickering when returning to the gallery
        hideSystemUI();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        activityGalleryBinding = null;
    }
    
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUI();
        }
    }

    /**
     * Traditional gallery behavior: status bar hidden, navigation bar visible and
     * transparent so a single swipe goes home. Delegates to {@link SystemBarsHelper}.
     */
    private void hideSystemUI() {
        NavHostFragment host = (NavHostFragment) getSupportFragmentManager()
                .findFragmentById(R.id.gallery_navigation_host);
        if (host != null && host.getNavController().getCurrentDestination() != null
                && host.getNavController().getCurrentDestination().getId() == R.id.imageLibraryFragment) {
            // Do not hide then immediately re-show the bars on each focus change.
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
            getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
            getWindow().setNavigationBarColor(android.graphics.Color.TRANSPARENT);
            androidx.core.view.WindowInsetsControllerCompat bars = androidx.core.view.WindowCompat
                    .getInsetsController(getWindow(), getWindow().getDecorView());
            bars.show(androidx.core.view.WindowInsetsCompat.Type.systemBars());
            bars.setAppearanceLightStatusBars(false);
            bars.setAppearanceLightNavigationBars(false);
        } else {
            SystemBarsHelper.applyCameraBars(this);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == GalleryFileOperations.REQUEST_PERM_DELETE) {
            boolean deleted = GalleryFileOperations.completeDeleteRequest(this, resultCode == Activity.RESULT_OK);
            NavHostFragment navHostFragment = (NavHostFragment) getSupportFragmentManager().findFragmentById(R.id.gallery_navigation_host);
            Fragment fragment = null;
            if (navHostFragment != null) {
                fragment = navHostFragment.getChildFragmentManager().getFragments().get(0);
            }
            if (fragment instanceof ImageViewerFragment) {
                ((ImageViewerFragment) fragment).handleImagesDeletedCallback(deleted);
            } else if (fragment instanceof ImageLibraryFragment) {
                ((ImageLibraryFragment) fragment).handleImagesDeletedCallback(deleted);
            }
        }
    }
}
