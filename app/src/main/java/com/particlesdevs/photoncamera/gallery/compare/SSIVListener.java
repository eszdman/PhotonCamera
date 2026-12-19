package com.particlesdevs.photoncamera.gallery.compare;

import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView;
import com.particlesdevs.photoncamera.gallery.views.CustomSSIV;

public abstract class SSIVListener implements SubsamplingScaleImageView.OnStateChangedListener, CustomSSIV.TouchCallBack {
    /** Image load or decoder swap: refresh sync without losing manual alignment. */
    public void onImageReady() {
    }

    /** A different photo pair no longer shares the previous manual alignment. */
    public void onPageSwitched() {
    }
}
