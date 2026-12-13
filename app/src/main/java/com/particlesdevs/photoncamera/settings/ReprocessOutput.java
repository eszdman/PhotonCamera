package com.particlesdevs.photoncamera.settings;

/** Gallery burst output, independent of the live camera's save mode. */
public enum ReprocessOutput {
    IMAGE_DNG("image_dng"), IMAGE("image"), DNG("dng");

    public final String value;

    ReprocessOutput(String value) { this.value = value; }

    public static ReprocessOutput parse(String value) {
        if (IMAGE.value.equals(value)) return IMAGE;
        if (DNG.value.equals(value)) return DNG;
        return IMAGE_DNG;
    }
}
