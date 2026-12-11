package com.particlesdevs.photoncamera.settings;

/** Persisted values of the still burst selector, including its legacy switch encodings. */
public enum BurstSaveMode {
    OFF("off"), ZIP("zip"), CRAW("craw"), CRAW_ONLY("craw_only");

    public final String value;
    BurstSaveMode(String value) { this.value = value; }

    public static BurstSaveMode parse(Object stored) {
        String value = String.valueOf(stored);
        if (CRAW_ONLY.value.equals(value)) return CRAW_ONLY;
        if (CRAW.value.equals(value)) return CRAW;
        if ("zip".equals(value) || "1".equals(value) || "true".equals(value)) return ZIP;
        return OFF;
    }
}
