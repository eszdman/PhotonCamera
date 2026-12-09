package com.particlesdevs.photoncamera.processing.postpipeline;

import android.graphics.Bitmap;
import androidx.annotation.Keep;

@Keep
public final class VulkanHistogram {
    static { System.loadLibrary("ncnnMl"); }

    private VulkanHistogram() {}

    /** Returns consecutive R, G and B bins for a software ARGB_8888 bitmap. */
    public static native int[] compute(Bitmap bitmap, int bins);
}
