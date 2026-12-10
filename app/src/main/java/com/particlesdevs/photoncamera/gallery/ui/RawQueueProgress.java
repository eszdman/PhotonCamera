package com.particlesdevs.photoncamera.gallery.ui;

import android.widget.TextView;

import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.helper.GalleryRawReprocessor;

/** Populates the active queue surface without consuming completion events. */
public final class RawQueueProgress {
    private RawQueueProgress() {}

    public static void bind(TextView title, TextView file, LinearProgressIndicator indicator,
                            GalleryRawReprocessor.State state) {
        String progress = title.getContext().getString(R.string.gallery_reprocess_queue_progress,
                Math.min(state.completed + 1, state.total), state.total);
        title.setText(progress);
        file.setText(state.currentName);
        indicator.setMax(state.total);
        indicator.setProgressCompat(state.completed, true);
        indicator.setContentDescription(progress);
    }
}
