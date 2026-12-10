package com.particlesdevs.photoncamera.gallery.effects;

import android.content.Context;
import android.view.View;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertTrue;

public class BackdropResumeTest {
    @Test public void returningToUnchangedGridInvalidatesSharedBackdropCopies() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            Context context = ApplicationProvider.getApplicationContext();
            LowResolutionColorView background = new LowResolutionColorView(context, new TileColorFieldDrawable());
            LowResolutionColorView header = new LowResolutionColorView(context, background);
            AtomicInteger redraws = new AtomicInteger();
            header.addCopyListener(redraws::incrementAndGet);
            background.dispatchWindowVisibilityChanged(View.GONE);
            int beforeResume = redraws.get();
            background.dispatchWindowVisibilityChanged(View.VISIBLE);
            assertTrue("All copies need a redraw even without new thumbnail samples", redraws.get() > beforeResume);
        });
    }
}
