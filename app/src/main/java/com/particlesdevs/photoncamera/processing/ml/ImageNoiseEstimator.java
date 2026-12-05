package com.particlesdevs.photoncamera.processing.ml;

import android.content.res.AssetManager;
import android.util.Pair;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import androidx.annotation.Keep;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.DynamicNoiseStore;
import java.nio.FloatBuffer;

/** Runs on the same square-root quad guide as KernelNet, before its sigma input is formed. */
@Keep
public final class ImageNoiseEstimator {
    static { System.loadLibrary("ncnnMl"); }
    private static native void loadModel(AssetManager assets);

    public static void ensureLoaded() {
        loadModel(PhotonCamera.getAppContext().getAssets());
    }
    private ImageNoiseEstimator() {}

    public static final class Prediction {
        public final float shot, offset, confidence;
        public final boolean covered;

        private Prediction(float[] values) {
            shot = values[0];
            offset = values[1];
            confidence = values[2];
            covered = values[3] != 0;
        }

        public Pair<Double, Double> resolve(Parameters capture, int iso, double exposureSeconds,
                                            boolean useMemory, double fallbackS, double fallbackO) {
            if (useMemory) {
                DynamicNoiseStore.NoiseEstimate stored = DynamicNoiseStore.dynamicNoiseStore.commitAndGet(
                        capture.physicalID, iso,
                        shot, offset, exposureSeconds, capture.binned, confidence);
                if (stored != null) return new Pair<>(stored.s, stored.o);
            }
            if (!covered && fallbackS > 0 && fallbackO >= 0) return new Pair<>(fallbackS, fallbackO);
            return new Pair<>((double)shot, (double)offset);
        }
    }

    public static Prediction predict(FloatBuffer guide, int width, int height, int stride, float layer) {
        ensureLoaded();
        return new Prediction(predictNative(guide, width, height, stride, layer));
    }

    private static native float[] predictNative(FloatBuffer guide, int width, int height, int stride, float layer);
}
