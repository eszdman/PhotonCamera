package com.particlesdevs.photoncamera.gallery.compare;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PointF;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;

import com.davemorrissey.labs.subscaleview.ImageSource;
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ComparisonSyncTest {
    @Test public void latestPositionWinsAcrossBatchedDrawsAndPaneSwitches() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(this::checkBatchedDraws);
    }

    void checkBatchedDraws() {
        Canvas canvas = new Canvas(Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888));
        SubsamplingScaleImageView upright = pane(240, 320, 0, canvas);
        for (int rotation : new int[]{90, 270}) {
            SubsamplingScaleImageView rotated = pane(640, 480, rotation, canvas);
            for (int batch = 0; batch < 100; batch++) {
                boolean forward = batch % 2 == 0;
                SubsamplingScaleImageView source = forward ? rotated : upright;
                SubsamplingScaleImageView target = forward ? upright : rotated;
                float zoom = 0, x = 0, y = 0;
                for (int i = 0; i < 5; i++) {
                    double phase = (batch * 5 + i) * .17;
                    zoom = 3f + (float) Math.cos(phase);
                    x = .5f + .16f * (float) Math.sin(phase);
                    y = .5f + .16f * (float) Math.cos(phase * .7);
                    source.setScaleAndCenter(zoom * source.getMinScale(),
                            new PointF(x * (forward ? 480 : 240), y * (forward ? 640 : 320)));
                    source.draw(canvas);
                    assertEquals(zoom, ScaleAndPan.Alignment.MATCH.sync(source, target, forward), 1e-5f);
                }
                // SSIV hasn't committed any of the five requests until the target draws.
                target.draw(canvas);
                assertEquals(zoom, target.getScale() / target.getMinScale(), 1e-5f);
                assertEquals(x, target.getCenter().x / (forward ? 240 : 480), 1e-5f);
                assertEquals(y, target.getCenter().y / (forward ? 320 : 640), 1e-5f);
            }
            rotated.recycle();
        }
        upright.recycle();
    }

    @Test public void manualAlignmentRecoversAfterZoomAndPanLimits() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(this::checkLimits);
    }

    void checkLimits() {
        Canvas canvas = new Canvas(Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888));
        SubsamplingScaleImageView first = pane(240, 320, 0, canvas);
        SubsamplingScaleImageView second = pane(240, 320, 0, canvas);
        second.setMaxScale(2f);
        first.setScaleAndCenter(1f, new PointF(96, 160));
        second.setScaleAndCenter(1.5f, new PointF(144, 160));
        first.draw(canvas);
        second.draw(canvas);
        ScaleAndPan.Alignment alignment = ScaleAndPan.Alignment.between(
                ScaleAndPan.capture(first), ScaleAndPan.capture(second));
        first.setScaleAndCenter(3f, new PointF(216, 160));
        first.draw(canvas);
        alignment.sync(first, second, true);
        second.draw(canvas);
        assertEquals(2f, second.getScale(), 1e-5f);
        assertEquals(210f, second.getCenter().x, 1e-3f);
        first.setScaleAndCenter(1f, new PointF(96, 160));
        first.draw(canvas);
        alignment.sync(first, second, true);
        second.draw(canvas);
        assertEquals(1.5f, second.getScale(), 1e-5f);
        assertEquals(144f, second.getCenter().x, 1e-3f);
        first.recycle();
        second.recycle();
    }

    private static SubsamplingScaleImageView pane(int w, int h, int rotation, Canvas canvas) {
        SubsamplingScaleImageView view = new SubsamplingScaleImageView(ApplicationProvider.getApplicationContext());
        view.setMaxScale(8f);
        view.setOrientation(rotation);
        view.layout(0, 0, 120, 160);
        view.setImage(ImageSource.bitmap(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)));
        view.draw(canvas);
        assertTrue(view.isReady());
        return view;
    }
}
