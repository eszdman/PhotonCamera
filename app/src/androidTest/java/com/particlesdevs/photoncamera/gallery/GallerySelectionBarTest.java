package com.particlesdevs.photoncamera.gallery;

import android.content.Intent;
import android.net.Uri;
import android.view.View;

import androidx.lifecycle.ViewModelProvider;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.databinding.FragmentGalleryImageLibraryBinding;
import com.particlesdevs.photoncamera.gallery.adapters.ImageGridAdapter;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.ui.GalleryActivity;
import com.particlesdevs.photoncamera.gallery.viewmodel.GalleryViewModel;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

public class GallerySelectionBarTest {
    private static GalleryItem image(int id, String name) {
        return new GalleryItem(new ImageFile(id, Uri.parse("content://test/" + name), name, 10 - id, 1, ""));
    }

    @Test public void barTracksCurrentSelectionAndRestoresBrowseControls() {
        Intent intent = new Intent(ApplicationProvider.getApplicationContext(), GalleryActivity.class)
                .setAction(Intent.ACTION_MAIN);
        try (ActivityScenario<GalleryActivity> scenario = ActivityScenario.launch(intent)) {
            scenario.onActivity(activity -> {
                new ViewModelProvider(activity).get(GalleryViewModel.class).getCurrentFolderImages()
                        .setValue(Arrays.asList(image(1, "one.jpg"), image(2, "two.dng"), image(3, "three.jpg")));
                View toolbar = activity.findViewById(R.id.gallery_toolbar);
                FragmentGalleryImageLibraryBinding ui = androidx.databinding.DataBindingUtil.getBinding((View) toolbar.getParent());
                ImageGridAdapter adapter = (ImageGridAdapter) ui.imageGridRv.getAdapter();
                assertNotNull(adapter);
                adapter.setSelectionRange(0, 0, true);
                ui.executePendingBindings();
                assertEquals(View.VISIBLE, ui.gallerySelectionBar.getVisibility());
                assertEquals(View.GONE, ui.galleryNavigation.getVisibility());
                assertFalse(ui.selectionCompare.isEnabled());
                assertEquals(View.GONE, ui.selectionReprocess.getVisibility());
                adapter.setSelectionRange(1, 1, true);
                assertTrue(ui.selectionCompare.isEnabled());
                assertEquals(View.VISIBLE, ui.selectionReprocess.getVisibility());
                ui.selectionAll.performClick();
                assertEquals(activity.getString(R.string.gallery_selected_count, 3), ui.selectionCount.getText().toString());
                assertFalse(ui.selectionCompare.isEnabled());
                ui.selectionClose.performClick();
                ui.executePendingBindings();
                assertTrue(adapter.getSelectedItems().isEmpty());
                assertEquals(View.GONE, ui.gallerySelectionBar.getVisibility());
                assertEquals(View.VISIBLE, ui.galleryNavigation.getVisibility());
            });
        }
    }
}
