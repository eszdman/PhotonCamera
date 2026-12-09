package com.particlesdevs.photoncamera.gallery.helper;

import androidx.navigation.NavController;
import androidx.navigation.NavDestination;

import com.particlesdevs.photoncamera.R;

/** Reuse one library entry, preserving a camera/external viewer beneath it. */
public final class GalleryNavigation {
    private GalleryNavigation() { }

    public static int initialDestination(String intentAction) {
        return android.content.Intent.ACTION_MAIN.equals(intentAction)
                ? R.id.imageLibraryFragment : R.id.imageViewerFragment;
    }

    public static void showLibrary(NavController controller) {
        showLibrary(controller, null);
    }

    public static void showLibrary(NavController controller,
            androidx.navigation.fragment.FragmentNavigator.Extras extras) {
        NavDestination destination = controller.getCurrentDestination();
        // Ignore repeated taps while the outgoing viewer is still animating.
        if (destination == null || destination.getId() != R.id.imageViewerFragment) return;
        if (!controller.popBackStack(R.id.imageLibraryFragment, false)) {
            // Keep the camera/external launch image below the first library entry.
            // Later photo -> tiles switches pop to this library instead of pushing
            // another one: launch image -> tiles -> selected image (at most).
            if (extras == null) controller.navigate(R.id.action_imageViewFragment_to_imageLibraryFragment);
            else controller.navigate(R.id.action_imageViewFragment_to_imageLibraryFragment, null, null, extras);
        }
    }
}
