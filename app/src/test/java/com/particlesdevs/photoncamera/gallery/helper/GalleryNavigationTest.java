package com.particlesdevs.photoncamera.gallery.helper;

import androidx.navigation.NavController;
import androidx.navigation.NavDestination;
import com.particlesdevs.photoncamera.R;
import org.junit.Test;
import static org.mockito.Mockito.*;

public class GalleryNavigationTest {
    private NavController viewer() {
        NavController controller = mock(NavController.class);
        NavDestination destination = mock(NavDestination.class);
        when(destination.getId()).thenReturn(R.id.imageViewerFragment);
        when(controller.getCurrentDestination()).thenReturn(destination);
        return controller;
    }

    @Test public void launcherStartsAtTilesButCameraAndExternalImagesStartAtViewer() {
        org.junit.Assert.assertEquals(R.id.imageLibraryFragment,
                GalleryNavigation.initialDestination(android.content.Intent.ACTION_MAIN));
        org.junit.Assert.assertEquals(R.id.imageViewerFragment, GalleryNavigation.initialDestination(null));
        org.junit.Assert.assertEquals(R.id.imageViewerFragment,
                GalleryNavigation.initialDestination(android.content.Intent.ACTION_VIEW));
    }

    @Test public void directViewerPassesSharedImageToLibrary() {
        NavController controller = viewer();
        androidx.navigation.fragment.FragmentNavigator.Extras extras =
                mock(androidx.navigation.fragment.FragmentNavigator.Extras.class);
        GalleryNavigation.showLibrary(controller, extras);
        verify(controller).navigate(R.id.action_imageViewFragment_to_imageLibraryFragment, null, null, extras);
    }

    @Test public void viewerOpenedFromTilesReturnsToExistingLibrary() {
        NavController controller = viewer();
        when(controller.popBackStack(R.id.imageLibraryFragment, false)).thenReturn(true);
        GalleryNavigation.showLibrary(controller);
        verify(controller).popBackStack(R.id.imageLibraryFragment, false);
        verify(controller, never()).navigate(anyInt());
    }

    @Test public void directlyLaunchedViewerOpensLibraryAboveLaunchImage() {
        NavController controller = viewer();
        when(controller.popBackStack(R.id.imageLibraryFragment, false)).thenReturn(false);
        GalleryNavigation.showLibrary(controller);
        verify(controller).navigate(R.id.action_imageViewFragment_to_imageLibraryFragment);
    }

    @Test public void repeatedPhotoTileSwitchesKeepOneLibraryAboveLaunchImage() {
        NavController controller = viewer();
        java.util.List<Integer> stack = new java.util.ArrayList<>();
        stack.add(R.id.imageViewerFragment);
        when(controller.popBackStack(R.id.imageLibraryFragment, false)).thenAnswer(call -> {
            int library = stack.indexOf(R.id.imageLibraryFragment);
            if (library < 0) return false;
            while (stack.size() > library + 1) stack.remove(stack.size() - 1);
            return true;
        });
        doAnswer(call -> { stack.add(R.id.imageLibraryFragment); return null; })
                .when(controller).navigate(R.id.action_imageViewFragment_to_imageLibraryFragment);
        GalleryNavigation.showLibrary(controller);
        for (int i = 0; i < 4; i++) {
            stack.add(R.id.imageViewerFragment); // select a photo in the tiles
            GalleryNavigation.showLibrary(controller);
            org.junit.Assert.assertEquals(2, stack.size());
        }
        stack.remove(stack.size() - 1); // Back from tiles
        org.junit.Assert.assertEquals(java.util.Collections.singletonList(R.id.imageViewerFragment), stack);
        verify(controller, times(1)).navigate(R.id.action_imageViewFragment_to_imageLibraryFragment);
    }

    @Test public void repeatedTapAfterDestinationChangesDoesNothing() {
        NavController controller = mock(NavController.class);
        NavDestination library = mock(NavDestination.class);
        when(library.getId()).thenReturn(R.id.imageLibraryFragment);
        when(controller.getCurrentDestination()).thenReturn(library);
        GalleryNavigation.showLibrary(controller);
        verify(controller, never()).popBackStack(anyInt(), anyBoolean());
        verify(controller, never()).navigate(anyInt());
    }
}
