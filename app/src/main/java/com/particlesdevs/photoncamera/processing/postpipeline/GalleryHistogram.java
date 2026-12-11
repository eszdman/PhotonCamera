package com.particlesdevs.photoncamera.processing.postpipeline;

import android.graphics.Bitmap;
import androidx.annotation.Keep;

@Keep
public final class GalleryHistogram {
    static { System.loadLibrary("galleryHistogram"); }

    private GalleryHistogram() {}

    /** Counts 256 consecutive bins per RGB channel directly from a software ARGB_8888 bitmap. */
    public static native int[] compute(Bitmap bitmap, int bins);
}
