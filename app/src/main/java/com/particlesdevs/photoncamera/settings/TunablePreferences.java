package com.particlesdevs.photoncamera.settings;

import java.util.ArrayList;
import java.util.Map;

/** Serialized preferences for the native post readers. No native catalog or UI initialization. */
public final class TunablePreferences {
    private TunablePreferences() {}

    public static boolean isTunable(String key) {
        return key != null && key.startsWith("pref_tunable_");
    }

    /** Alternating keys and stored values; native readers own parsing and defaults. */
    public static String[] snapshot(Map<String, ?> preferences) {
        ArrayList<String> pairs = new ArrayList<>();
        for (Map.Entry<String, ?> entry : preferences.entrySet()) {
            if (!isTunable(entry.getKey())) continue;
            pairs.add(entry.getKey());
            pairs.add(String.valueOf(entry.getValue()));
        }
        return pairs.toArray(new String[0]);
    }
}
