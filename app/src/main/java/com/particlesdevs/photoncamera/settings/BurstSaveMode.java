package com.particlesdevs.photoncamera.settings;

/** Persisted values of the still burst selector, including its legacy switch encodings. */
public enum BurstSaveMode {
    OFF("off"), ZIP("zip"), CRAW("craw");

    public final String value;
    BurstSaveMode(String value) { this.value = value; }

    public static BurstSaveMode parse(Object stored) {
        String value = String.valueOf(stored);
        if ("craw".equals(value)) return CRAW;
        if ("zip".equals(value) || "1".equals(value) || "true".equals(value)) return ZIP;
        return OFF;
    }
}
