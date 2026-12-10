package com.particlesdevs.photoncamera.gallery.ui;

import android.content.Context;
import android.os.Build;
import android.view.accessibility.AccessibilityManager;

public final class DeleteFeedback {
    public static final String RESULT_KEY = "gallery_delete_feedback";
    public static final String MESSAGE = "message";

    private DeleteFeedback() {}

    public static int durationMillis(Context context) {
        int duration = 3000;
        AccessibilityManager manager = context.getSystemService(AccessibilityManager.class);
        return Build.VERSION.SDK_INT >= 29 && manager != null
                ? manager.getRecommendedTimeoutMillis(duration, AccessibilityManager.FLAG_CONTENT_TEXT) : duration;
    }
}
