package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.preference.PreferenceManager;

import com.particlesdevs.photoncamera.util.Log;
import com.particlesdevs.photoncamera.settings.TunableSettingsAdapter.Setting;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Manager for tunable settings - provides reset functionality
 */
public class TunableSettingsManager {
    private static final String TAG = "TunableSettingsMgr";
    private static final List<Class<?>> REGISTERED_CLASSES = new ArrayList<>();
    private static boolean autoRegistered = false;
    
    static final String LEGACY_MERGE_KEY = "pref_merge_seekbar_key";
    public static final String MERGE_STRENGTH_KEY = "pref_tunable_esd4d_mergestrength";
    private static final String MERGE_TYPE_KEY = "pref_tunable_esd4d_mergetype";

    /** Mirror MergeFrames: only Current and CFA Coverage need a burst kernel map. */
    public static boolean mergeUsesKernelNet(Context context) {
        String mode = PreferenceManager.getDefaultSharedPreferences(context).getString(MERGE_TYPE_KEY, "phased");
        mode = canonicalMergeType(mode);
        return "current".equals(mode) || "cfaCoverage".equals(mode);
    }

    public static String canonicalMergeType(String value) {
        if ("tangent".equals(value)) return "rapid";
        if ("hybrid".equals(value)) return "phased";
        if ("cfaCoverageLanczos".equals(value)) return "cfaCoverage";
        return value;
    }

    private static final String DEMOSAIC_KEY = "pref_tunable_postpipeline_demosaicingmethod";

    private static String migrateOption(String key, String value) {
        // Old backups serialized the numeric slider as a floating-point value.
        if (DEMOSAIC_KEY.equals(key)) {
            if ("0.0".equals(value)) return "0";
            if ("1.0".equals(value)) return "1";
        }
        return MERGE_TYPE_KEY.equals(key) ? canonicalMergeType(value) : value;
    }

    public static void migrateTunables(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        if (prefs.contains(LEGACY_MERGE_KEY)) {
            SharedPreferences.Editor editor = prefs.edit().remove(LEGACY_MERGE_KEY);
            if (!prefs.contains(MERGE_STRENGTH_KEY)) {
                try {
                    float strength = Float.parseFloat(prefs.getAll().get(LEGACY_MERGE_KEY).toString());
                    if (Float.isFinite(strength)) editor.putFloat(MERGE_STRENGTH_KEY, strength);
                } catch (NumberFormatException ignored) {
                    // Invalid legacy values fall back to the native default.
                }
            }
            editor.apply();
        }
        if (prefs.contains(DEMOSAIC_KEY)) {
            Object method = prefs.getAll().get(DEMOSAIC_KEY);
            if (method instanceof Number) {
                prefs.edit().putString(DEMOSAIC_KEY, migrateOption(DEMOSAIC_KEY, method.toString())).apply();
            }
        }
        String mergeType = prefs.getString(MERGE_TYPE_KEY, null);
        String migrated = migrateOption(MERGE_TYPE_KEY, mergeType);
        if (mergeType != null && !mergeType.equals(migrated)) {
            prefs.edit().putString(MERGE_TYPE_KEY, migrated).apply();
        }
        String oldKey = "pref_tunable_esd4d_haliderefineflow";
        if (!prefs.contains(oldKey)) return;
        String newKey = "pref_tunable_esd4d_refinenet";
        SharedPreferences.Editor editor = prefs.edit();
        if (!prefs.contains(newKey)) editor.putInt(newKey, prefs.getInt(oldKey, 0));
        editor.remove(oldKey).apply();
    }

    /**
     * Register a class for tunable management
     */
    public static void registerClass(Class<?> clazz) {
        if (!REGISTERED_CLASSES.contains(clazz)) {
            REGISTERED_CLASSES.add(clazz);
        }
    }
    
    /**
     * Automatically register all tunable classes.
     * This ensures classes are registered even if the tunable settings screen is never opened.
     */
    public static void ensureTunableClassesRegistered() {
        if (autoRegistered) {
            return; // Already registered
        }
        
        Log.d(TAG, "Auto-registering tunable classes...");
        
        for (Class<?> clazz : TunableRegistry.TUNABLE_CLASSES) {
            registerClass(clazz);
        }
        
        autoRegistered = true;
        Log.d(TAG, "Auto-registered " + REGISTERED_CLASSES.size() + " tunable classes");
    }
    
    /**
     * Reset all tunable preferences to their default values by removing persisted values.
     * This allows annotation defaults to always be used for non-customized values.
     */
    public static void resetAllToDefaults(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        SharedPreferences.Editor editor = prefs.edit();
        
        for (Setting setting : TunableSettingsAdapter.settings(REGISTERED_CLASSES)) {
            editor.remove(setting.key);
        }
        editor.apply();
    }

    /**
     * Get count of registered tunable classes
     */
    public static int getRegisteredClassCount() {
        return REGISTERED_CLASSES.size();
    }
    
    /**
     * Export tunable settings to a map (only values that differ from defaults)
     * @param context Context for SharedPreferences
     * @return Map of tunable settings with format: "ClassName.fieldName" -> value
     */
    public static Map<String, Object> exportTunableSettings(Context context) {
        Map<String, Object> tunableSettings = new HashMap<>();
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        
        Map<String, ?> values = prefs.getAll();
        for (Setting setting : TunableSettingsAdapter.settings(REGISTERED_CLASSES)) {
            Object value = values.get(setting.key);
            if (setting.storesText()) {
                if (value instanceof String && !((String) value).isEmpty())
                    tunableSettings.put(setting.backupKey, value);
            } else if (value instanceof Number) {
                float current = ((Number) value).floatValue();
                if (Math.abs(current - (float) setting.defaultValue) > 0.0001f)
                    tunableSettings.put(setting.backupKey, current);
            }
        }

        Log.d(TAG, "Exported " + tunableSettings.size() + " non-default tunable settings");
        return tunableSettings;
    }
    
    /**
     * Import tunable settings from a map (using native types)
     * @param context Context for SharedPreferences
     * @param tunableSettings Map of tunable settings
     */
    public static void importTunableSettings(Context context, Map<String, Object> tunableSettings) {
        if (tunableSettings == null || tunableSettings.isEmpty()) {
            Log.d(TAG, "No tunable settings to import");
            return;
        }
        
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        SharedPreferences.Editor editor = prefs.edit();
        
        for (Setting setting : TunableSettingsAdapter.settings(REGISTERED_CLASSES)) {
            Object value = tunableSettings.get(setting.backupKey);
            if (value == null) continue;
            if (setting.storesText()) {
                String text = value.toString();
                if (!text.isEmpty()) editor.putString(setting.key, migrateOption(setting.key, text));
            } else if (value instanceof Number) {
                Number number = (Number) value;
                if (setting.storesFloat()) editor.putFloat(setting.key, number.floatValue());
                else editor.putInt(setting.key, number.intValue());
            }
        }
        editor.apply();
    }
}
