package com.particlesdevs.photoncamera.settings;

/** Java-owned settings and actions. Native settings are discovered through TunableSettingsAdapter. */
public final class TunableRegistry {

    private TunableRegistry() {}

    public static final Class<?>[] TUNABLE_CLASSES = {
        com.particlesdevs.photoncamera.ui.camera.CameraUIViewImpl.class,
        DynamicNoiseStore.class,
        HotPixelStore.class,
        com.particlesdevs.photoncamera.processing.render.Parameters.class,
        com.particlesdevs.photoncamera.processing.ImageSaverSettings.class,
    };
}
