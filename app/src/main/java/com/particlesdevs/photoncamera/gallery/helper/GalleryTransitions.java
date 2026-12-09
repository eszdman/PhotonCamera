package com.particlesdevs.photoncamera.gallery.helper;

import android.view.animation.PathInterpolator;
import androidx.fragment.app.Fragment;
import androidx.transition.Transition;
import com.google.android.material.transition.Hold;

/** One shared image surface expands out of its tile and contracts back into it. */
public final class GalleryTransitions {
    public static final String PHOTO = "gallery_photo";
    private GalleryTransitions() { }

    public static String tileName(long id) { return PHOTO + "_" + id; }

    public static void configure(Fragment fragment) {
        fragment.setSharedElementEnterTransition(transform());
        fragment.setSharedElementReturnTransition(transform());
        // The photo animator owns the backdrop and endpoint visibility. A second
        // fragment fade would expose/duplicate the live image during the morph.
        fragment.setEnterTransition(new Hold().setDuration(300));
        fragment.setExitTransition(new Hold().setDuration(300));
        fragment.setReenterTransition(new Hold().setDuration(300));
        fragment.setReturnTransition(new Hold().setDuration(300));
    }

    private static Transition transform() {
        return new GalleryPhotoTransition().setDuration(300)
                .setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
    }
}
