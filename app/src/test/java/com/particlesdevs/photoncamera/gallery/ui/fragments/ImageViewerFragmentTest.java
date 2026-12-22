package com.particlesdevs.photoncamera.gallery.ui.fragments;

import android.net.Uri;

import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static com.particlesdevs.photoncamera.gallery.ui.fragments.ImageViewerFragment.edgeTapTarget;
import static com.particlesdevs.photoncamera.gallery.ui.fragments.ImageViewerFragment.fileAt;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;

public class ImageViewerFragmentTest {
    @Test public void deleteConfirmationAfterLastItemDisappearsIsIgnored() {
        Uri uri = mock(Uri.class);
        ImageFile file = new ImageFile(1, uri, "photo.jpg", 0, 0, "");
        List<GalleryItem> items = new ArrayList<>();
        items.add(new GalleryItem(file));
        assertSame(file, fileAt(items, 0, null));

        items.clear();
        assertNull(fileAt(items, 0, uri));
        assertNull(fileAt(items, 0, null));
    }

    @Test public void deleteConfirmationRequiresTheSamePhotoAfterRefresh() {
        Uri uri = mock(Uri.class);
        ImageFile target = new ImageFile(1, uri, "photo.jpg", 0, 0, "");
        ImageFile other = new ImageFile(2, mock(Uri.class), "other.jpg", 0, 0, "");
        List<GalleryItem> items = List.of(new GalleryItem(other), new GalleryItem(target));
        assertNull(fileAt(items, 0, uri));
        assertSame(target, fileAt(items, 1, uri));
        assertNull(fileAt(items, 2, uri));
        assertNull(fileAt(items, -1, uri));
    }

    @Test public void edgeTapsFollowPagerDirection() {
        assertEquals(0, edgeTapTarget(1, 3, 0.1f, false));
        assertEquals(2, edgeTapTarget(1, 3, 0.9f, false));
        assertEquals(2, edgeTapTarget(1, 3, 0.1f, true));
        assertEquals(0, edgeTapTarget(1, 3, 0.9f, true));
    }

    @Test public void centerAndNonTouchClicksKeepTheCurrentPhoto() {
        assertEquals(1, edgeTapTarget(1, 3, 0.5f, false));
        assertEquals(1, edgeTapTarget(1, 3, Float.NaN, false));
    }

    @Test public void stopsAtBothEnds() {
        assertEquals(0, edgeTapTarget(0, 3, 0f, false));
        assertEquals(2, edgeTapTarget(2, 3, 1f, false));
        assertEquals(0, edgeTapTarget(0, 1, 0.9f, false));
    }
}
