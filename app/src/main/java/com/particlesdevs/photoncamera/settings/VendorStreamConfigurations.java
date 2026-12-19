package com.particlesdevs.photoncamera.settings;

import android.hardware.camera2.CameraCharacteristics;
import android.util.Size;

import com.particlesdevs.photoncamera.api.CameraReflectionApi;
import com.particlesdevs.photoncamera.util.RawFormat;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** One sensor's optional vendor outputs. Defer enumeration until a manual request or Quad Bayer needs it. */
public final class VendorStreamConfigurations {
    private record Output(int format, int width, int height) {}

    private final CameraCharacteristics sensor;
    private final Set<Output> outputs = new LinkedHashSet<>();
    private final Set<Size> rawSizes = new LinkedHashSet<>();
    private boolean loaded;

    public VendorStreamConfigurations(CameraCharacteristics sensor) {
        this.sensor = sensor;
    }

    private void load() {
        if (loaded) return;
        loaded = true;
        List<?> keys = null;
        try {
            keys = CameraReflectionApi.getCameraCharacteristicsKeys(sensor, null, false);
        } catch (LinkageError | RuntimeException ignored) {
            // Native metadata access is optional. Try the public subset below.
        }
        if (keys == null) {
            try {
                keys = sensor.getKeys();
            } catch (RuntimeException | AssertionError ignored) {
                // CameraCharacteristics asserts when a partial sensor has no availableCharacteristicsKeys.
                return;
            }
        }
        for (Object item : keys) {
            if (!(item instanceof CameraCharacteristics.Key<?> key)) continue;
            String name = key.getName().toLowerCase(Locale.ROOT);
            if (name.startsWith("android.")) continue;
            try {
                if (name.contains("streamconfigurations")) {
                    if (sensor.get(key) instanceof int[] values) addOutputs(values);
                } else if (name.contains("raw.size")) {
                    // Size-only tags can guide Quad Bayer, but never establish a packed format.
                    Object value = sensor.get(key);
                    if (value instanceof Size size) rawSizes.add(size);
                    if (value instanceof int[] sizes) {
                        for (int i = 0; i + 1 < sizes.length; i += 2) {
                            if (sizes[i] > 0 && sizes[i + 1] > 0) rawSizes.add(new Size(sizes[i], sizes[i + 1]));
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // A broken vendor tag must not hide the other outputs.
            }
        }
    }

    private void addOutputs(int[] values) {
        // Camera HAL tuples: format, width, height, direction (0 = output, 1 = input).
        if (values.length % 4 != 0) return;
        for (int i = 0; i < values.length; i += 4) {
            int format = values[i], width = values[i + 1], height = values[i + 2];
            if (values[i + 3] != 0 || width <= 0 || height <= 0) continue;
            if (RawFormat.packedBits(format) != 0 && (width % 4 != 0 || height % 2 != 0)) continue;
            outputs.add(new Output(format, width, height));
        }
    }

    int[] formats() {
        load();
        return outputs.stream().mapToInt(Output::format).distinct().toArray();
    }

    boolean supports(int format, Size target) {
        load();
        return outputs.contains(new Output(format, target.getWidth(), target.getHeight()));
    }

    public void addQuadBayerSizes(int format, List<Size> targets) {
        load();
        for (Output output : outputs) {
            if (output.format == format) targets.add(new Size(output.width, output.height));
        }
        targets.addAll(rawSizes);
    }
}
