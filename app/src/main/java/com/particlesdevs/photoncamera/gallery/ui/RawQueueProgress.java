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
        double partial = 0;
        if (state.totalFrames > 0) {
            progress = title.getContext().getString(R.string.gallery_reprocess_frame_progress,
                    progress, state.completedFrames, state.totalFrames);
            partial = (double) state.completedFrames / state.totalFrames;
        }
        title.setText(progress);
        file.setText(state.currentName);
        indicator.setMax(10000);
        indicator.setProgressCompat((int) (10000 * (state.completed + partial) / Math.max(1, state.total)), true);
        indicator.setContentDescription(progress);
    }
}
