package com.particlesdevs.photoncamera.gallery.adapters;

import android.content.res.Resources;
import android.util.DisplayMetrics;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.helper.Constants;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.MockedConstruction;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ImageGridAdapterTest {
    private GalleryItem image(long id, int day) {
        return image(id, 2026, Calendar.DECEMBER, day);
    }

    private GalleryItem image(long id, int year, int month, int day) {
        Calendar date = Calendar.getInstance();
        date.clear();
        date.set(year, month, day, 12, 0);
        return new GalleryItem(new ImageFile(id, null, "photo.jpg", date.getTimeInMillis(), 10, ""));
    }

    @Test public void denseHeadersMapBackToOriginalGalleryPositions() throws Exception {
        // Android's Observable constructor is stubbed in local JVM tests; notifications
        // are irrelevant here, while all adapter indexing code runs unchanged.
        try (MockedConstruction<?> notifications = mockConstruction(Class.forName(
                "androidx.recyclerview.widget.RecyclerView$AdapterDataObservable"));
             MockedStatic<Resources> resources = mockStatic(Resources.class)) {
            Resources system = mock(Resources.class);
            resources.when(Resources::getSystem).thenReturn(system);
            when(system.getDisplayMetrics()).thenReturn(new DisplayMetrics());
            ImageGridAdapter adapter = new ImageGridAdapter(
                    Arrays.asList(image(1, 9), image(2, 8), image(3, 2026, Calendar.NOVEMBER, 30)), Constants.GALLERY_ITEM_TYPE_GRID);
            adapter.setDenseGrid(true);
            assertEquals(5, adapter.getItemCount());
            assertTrue(adapter.isDateHeader(0));
            assertTrue(adapter.isDateHeader(3));
            assertEquals(-1, adapter.getGalleryPosition(0));
            assertEquals(-1, adapter.getGalleryPosition(3));
            assertEquals(-1, adapter.getGalleryPosition(5));
            for (int index = 0; index < 3; index++) {
                assertEquals(index, adapter.getGalleryPosition(adapter.getAdapterPositionForGallery(index)));
            }
            ImageGridAdapter observed = spy(adapter);
            observed.deselectAll();
            verify(observed, never()).notifyDataSetChanged();
            assertEquals(3, adapter.getItemId(4));
            assertNotEquals(adapter.getItemId(0), adapter.getItemId(1));
            adapter.setGalleryItemList(Collections.emptyList());
            assertEquals(0, adapter.getItemCount());
            assertEquals(-1, adapter.getAdapterPositionForGallery(0));
            adapter.setGalleryItemList(Collections.singletonList(image(4, 7)));
            assertEquals(2, adapter.getItemCount());
            adapter.setDenseGrid(false);
            assertEquals(1, adapter.getItemCount());
            assertEquals(0, adapter.getGalleryPosition(0));
        }
    }

    @Test public void dragRangesAreIdempotentBidirectionalAndSkipHeaders() throws Exception {
        try (MockedConstruction<?> notifications = mockConstruction(Class.forName(
                "androidx.recyclerview.widget.RecyclerView$AdapterDataObservable"));
             MockedStatic<Resources> resources = mockStatic(Resources.class)) {
            Resources system = mock(Resources.class);
            resources.when(Resources::getSystem).thenReturn(system);
            when(system.getDisplayMetrics()).thenReturn(new DisplayMetrics());
            ImageGridAdapter adapter = new ImageGridAdapter(
                    Arrays.asList(image(1, 9), image(2, 8), image(3, 2026, Calendar.NOVEMBER, 30)), Constants.GALLERY_ITEM_TYPE_GRID);
            adapter.setDenseGrid(true);
            adapter.setSelectionRange(1, 1, true);
            adapter.setSelectionRange(1, 1, true);
            assertEquals(1, adapter.getSelectedItems().size());
            adapter.setSelectionRange(1, 4, true);
            assertEquals(3, adapter.getSelectedItems().size());
            adapter.setSelectionRange(4, 1, true);
            assertEquals(3, adapter.getSelectedItems().size());
            adapter.setSelectionRange(4, 2, false);
            assertEquals(1, adapter.getSelectedItems().size());
            assertEquals(1, adapter.getSelectedItems().get(0).getFile().getId());
            adapter.setSelectionRange(0, 4, false);
            assertTrue(adapter.getSelectedItems().isEmpty());
        }
    }

    @Test public void monthsPackDifferentDaysAndSeparateYearsInEitherSortOrder() throws Exception {
        try (MockedConstruction<?> notifications = mockConstruction(Class.forName(
                "androidx.recyclerview.widget.RecyclerView$AdapterDataObservable"));
             MockedStatic<Resources> resources = mockStatic(Resources.class)) {
            Resources system = mock(Resources.class);
            resources.when(Resources::getSystem).thenReturn(system);
            when(system.getDisplayMetrics()).thenReturn(new DisplayMetrics());
            java.util.List<GalleryItem> images = Arrays.asList(
                    image(1, 2026, Calendar.JANUARY, 31),
                    image(2, 2026, Calendar.JANUARY, 15),
                    image(3, 2026, Calendar.JANUARY, 1),
                    image(4, 2025, Calendar.DECEMBER, 31),
                    image(5, 2025, Calendar.JANUARY, 31));
            ImageGridAdapter adapter = new ImageGridAdapter(images, Constants.GALLERY_ITEM_TYPE_GRID);
            adapter.setDenseGrid(true);
            assertEquals(8, adapter.getItemCount()); // Five photos, three month/year groups.
            assertTrue(adapter.isDateHeader(0));
            assertTrue(adapter.isDateHeader(4));
            assertTrue(adapter.isDateHeader(6));
            assertFalse(adapter.isDateHeader(2));
            assertFalse(adapter.isDateHeader(3));
            for (int i = 0; i < images.size(); i++) {
                assertEquals(i, adapter.getGalleryPosition(adapter.getAdapterPositionForGallery(i)));
            }
            java.util.List<GalleryItem> ascending = new java.util.ArrayList<>(images);
            Collections.reverse(ascending);
            adapter.setGalleryItemList(ascending);
            assertEquals(8, adapter.getItemCount());
            assertTrue(adapter.isDateHeader(0));
            assertTrue(adapter.isDateHeader(2));
            assertTrue(adapter.isDateHeader(4));
            assertFalse(adapter.isDateHeader(6));
            assertFalse(adapter.isDateHeader(7));
        }
    }

    @Test public void toolbarMonthOmitsOnlyFirstHeaderAndPreservesPhotoMapping() throws Exception {
        try (MockedConstruction<?> notifications = mockConstruction(Class.forName(
                "androidx.recyclerview.widget.RecyclerView$AdapterDataObservable"));
             MockedStatic<Resources> resources = mockStatic(Resources.class)) {
            Resources system = mock(Resources.class);
            resources.when(Resources::getSystem).thenReturn(system);
            when(system.getDisplayMetrics()).thenReturn(new DisplayMetrics());
            ImageGridAdapter adapter = new ImageGridAdapter(Arrays.asList(
                    image(1, 9), image(2, 8), image(3, 2026, Calendar.NOVEMBER, 30)),
                    Constants.GALLERY_ITEM_TYPE_GRID);
            adapter.setFirstMonthInToolbar(true);
            adapter.setDenseGrid(true);
            assertEquals(4, adapter.getItemCount());
            assertFalse(adapter.isDateHeader(0));
            assertTrue(adapter.isDateHeader(2));
            assertEquals(adapter.getMonthLabel(0), adapter.getMonthLabel(1));
            assertNotEquals(adapter.getMonthLabel(1), adapter.getMonthLabel(2));
            assertEquals(adapter.getMonthLabel(2), adapter.getMonthLabel(3));
            for (int i = 0; i < 3; i++) {
                assertEquals(i, adapter.getGalleryPosition(adapter.getAdapterPositionForGallery(i)));
            }
            assertEquals("", adapter.getMonthLabel(-1));
            adapter.setFirstMonthInToolbar(false);
            assertEquals(5, adapter.getItemCount());
            assertTrue(adapter.isDateHeader(0));
        }
    }

    @Test public void denseOptInDoesNotChangeFolderStrip() throws Exception {
        // Android's Observable constructor is stubbed in local JVM tests; notifications
        // are irrelevant here, while all adapter indexing code runs unchanged.
        try (MockedConstruction<?> notifications = mockConstruction(Class.forName(
                "androidx.recyclerview.widget.RecyclerView$AdapterDataObservable"));
             MockedStatic<Resources> resources = mockStatic(Resources.class)) {
            Resources system = mock(Resources.class);
            resources.when(Resources::getSystem).thenReturn(system);
            when(system.getDisplayMetrics()).thenReturn(new DisplayMetrics());
            ImageGridAdapter adapter = new ImageGridAdapter(
                    Arrays.asList(image(1, 9), image(2, 8)), Constants.GALLERY_ITEM_TYPE_LINEAR_FOLDER);
            adapter.setDenseGrid(true);
            assertEquals(2, adapter.getItemCount());
            assertFalse(adapter.isDateHeader(0));
            assertEquals(1, adapter.getGalleryPosition(1));
        }
    }
}
