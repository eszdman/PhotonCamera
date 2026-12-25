package com.particlesdevs.photoncamera.ui.guide;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Main process only. Keep onboarding separate from camera settings resets and imports. */
public final class UserGuidePreferences {
    private static final String SHOW_ON_STARTUP = "show_on_startup";

    private UserGuidePreferences() {}

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("user_guide", Context.MODE_PRIVATE);
    }

    public static boolean shouldShowOnStartup(Context context, Intent intent, boolean secureSession) {
        // Splash forwards MAIN for launcher starts; crash recovery and app restarts have no action.
        return !secureSession && intent != null && Intent.ACTION_MAIN.equals(intent.getAction())
                && preferences(context).getBoolean(SHOW_ON_STARTUP, true);
    }

    public static void skip(Context context) {
        preferences(context).edit().putBoolean(SHOW_ON_STARTUP, false).apply();
    }
}
