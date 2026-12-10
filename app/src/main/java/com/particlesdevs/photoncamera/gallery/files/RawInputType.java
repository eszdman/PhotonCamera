package com.particlesdevs.photoncamera.gallery.files;

import java.util.Locale;

/** Display-name classification also works for document URIs without file extensions. */
public enum RawInputType {
    DNG, ZIP, CRAW, OTHER;

    public boolean isArchive() { return this == ZIP || this == CRAW; }

    public static RawInputType of(String name) {
        if (name == null) return OTHER;
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".dng")) return DNG;
        if (lower.endsWith(".zip")) return ZIP;
        if (lower.endsWith(".craw")) return CRAW;
        return OTHER;
    }
}
