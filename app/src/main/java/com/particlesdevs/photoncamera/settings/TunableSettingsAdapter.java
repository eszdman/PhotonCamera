package com.particlesdevs.photoncamera.settings;

import androidx.annotation.Keep;
import com.google.gson.Gson;
import com.particlesdevs.photoncamera.settings.annotations.Tunable;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Reads the native settings catalog once. Java-owned controls use the same preference descriptors. */
@Keep
public final class TunableSettingsAdapter {
    private static final Group[] nativeGroups;
    private static final Group merge;

    static {
        System.loadLibrary("ncnnMl");
        String[] metadata = readMetadata();
        Gson gson = new Gson();
        nativeGroups = new Group[metadata.length];
        Group packed = null;
        for (int i = 0; i < metadata.length; i++) {
            Group group = gson.fromJson(metadata[i], Group.class);
            nativeGroups[i] = group;
            for (Setting field : group.fields) field.setGroup(group.group);
            if ("ESD4D".equals(group.group)) packed = group;
        }
        if (packed == null) throw new IllegalStateException("Missing ESD4D settings metadata");
        merge = packed;
    }

    private TunableSettingsAdapter() {}
    private static native String[] readMetadata();

    @Keep
    private static final class Group {
        String group;
        long packetTag;
        Setting[] fields;
    }

    @Keep
    enum Type {
        BOOLEAN, INTEGER, DECIMAL, CHOICE, TEXT, FILE;

        static Type of(Class<?> type, Tunable annotation) {
            if (type == boolean.class || type == Boolean.class) return BOOLEAN;
            if (type == float.class || type == double.class || type == Float.class || type == Double.class) return DECIMAL;
            if (type == java.io.File.class) return FILE;
            if (type == String.class) return annotation.entryValues().length == 0 ? TEXT : CHOICE;
            return INTEGER;
        }
    }

    @Keep
    static final class Setting {
        String name, title, category, description;
        Type type;
        float min, max, step;
        double defaultValue;
        String[] entries, entryValues;
        int[] allowedPngSizes;
        transient String key, backupKey;

        private void setGroup(String group) {
            key = ("pref_tunable_" + group + "_" + name).toLowerCase(Locale.ROOT);
            backupKey = group + "." + name;
        }

        boolean storesText() {
            return type == Type.FILE || type == Type.CHOICE || type == Type.TEXT || step == 0;
        }

        boolean storesFloat() {
            return step != Math.floor(step);
        }

        private double packetValue(Object value) {
            if (value == null) return defaultValue;
            if (entryValues.length > 0) {
                if (!(value instanceof String) || ((String) value).trim().isEmpty()) return defaultValue;
                return Math.max(0, Arrays.asList(entryValues).indexOf(value));
            }
            if (value instanceof Number) {
                double number = ((Number) value).doubleValue();
                return type == Type.BOOLEAN ? (number == 0 ? 0 : 1) : number;
            }
            return defaultValue;
        }

        // Native choice defaults are enum indices, not the serialized preference values.
        String defaultEntryValue() {
            int index = (int) defaultValue;
            return entryValues[index >= 0 && index < entryValues.length ? index : 0];
        }

        // Only Java @Tunable annotations permit a numeric entry value before an index.
        private int javaChoiceIndex() {
            for (int i = 0; i < entryValues.length; i++) {
                try {
                    if (Float.parseFloat(entryValues[i]) == defaultValue) return i;
                } catch (NumberFormatException ignored) {
                    // Text choices are selected by index.
                }
            }
            return (int) defaultValue;
        }

        static Setting fromJava(Field field, Tunable annotation) {
            Setting setting = new Setting();
            setting.name = field.getName();
            setting.type = Type.of(field.getType(), annotation);
            setting.title = annotation.title();
            setting.category = annotation.category();
            setting.description = annotation.description();
            setting.min = annotation.min();
            setting.max = annotation.max();
            setting.step = annotation.step();
            setting.defaultValue = annotation.defaultValue() == -999999f ? setting.min : annotation.defaultValue();
            setting.entries = annotation.entries();
            setting.entryValues = annotation.entryValues();
            if (setting.type == Type.CHOICE) setting.defaultValue = setting.javaChoiceIndex();
            setting.allowedPngSizes = annotation.allowedPngSizes();
            setting.setGroup(field.getDeclaringClass().getSimpleName());
            return setting;
        }
    }

    static List<Setting> settings(Iterable<Class<?>> javaClasses) {
        List<Setting> result = new ArrayList<>();
        for (Group group : nativeGroups) result.addAll(Arrays.asList(group.fields));
        for (Class<?> owner : javaClasses) {
            for (Field field : owner.getDeclaredFields()) {
                Tunable annotation = field.getAnnotation(Tunable.class);
                if (annotation != null) result.add(Setting.fromJava(field, annotation));
            }
        }
        return result;
    }

    public static double[] mergePacket(Map<String, ?> preferences) {
        double[] packet = new double[merge.fields.length + 1];
        packet[0] = merge.packetTag;
        for (int i = 0; i < merge.fields.length; i++) {
            Setting setting = merge.fields[i];
            packet[i + 1] = setting.packetValue(preferences.get(setting.key));
        }
        return packet;
    }
}
