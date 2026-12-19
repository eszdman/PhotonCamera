package com.particlesdevs.photoncamera.gallery.compare;

import android.graphics.PointF;

import androidx.annotation.Nullable;

import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView;

/** Zoom relative to fit, and the viewport center as fractions of the upright image. */
public record ScaleAndPan(float zoom, float x, float y) {
    // SSIV centers are already oriented, but getSWidth/getSHeight are stored file dimensions.
    private static boolean swapsAxes(SubsamplingScaleImageView view) {
        int orientation = view.getAppliedOrientation();
        return orientation == 90 || orientation == 270;
    }

    private static boolean ready(@Nullable SubsamplingScaleImageView view) {
        return view != null && view.isReady() && view.getSWidth() > 0 && view.getSHeight() > 0
                && view.getMinScale() > 0f;
    }

    @Nullable
    public static ScaleAndPan capture(@Nullable SubsamplingScaleImageView view) {
        if (!ready(view) || view.getScale() <= 0f) return null;
        PointF center = view.getCenter();
        if (center == null) return null;
        boolean swap = swapsAxes(view);
        return new ScaleAndPan(view.getScale() / view.getMinScale(),
                center.x / (swap ? view.getSHeight() : view.getSWidth()),
                center.y / (swap ? view.getSWidth() : view.getSHeight()));
    }

    /** Returns the queued zoom for the scale label, or zero if the pane isn't ready. */
    public float applyTo(@Nullable SubsamplingScaleImageView view) {
        if (!ready(view)) return 0f;
        boolean swap = swapsAxes(view);
        float fit = view.getMinScale();
        // Clamp before SSIV computes the translation, not after, to retain the requested center.
        float scale = Math.min(view.getMaxScale(), Math.max(fit, zoom * fit));
        view.setScaleAndCenter(scale, new PointF(
                x * (swap ? view.getSHeight() : view.getSWidth()),
                y * (swap ? view.getSWidth() : view.getSHeight())));
        return scale / fit;
    }

    /** Fixed first-to-second mapping. Only re-enabling sync establishes a manual offset. */
    public record Alignment(float zoomFactor, float dx, float dy) {
        public static final Alignment MATCH = new Alignment(1f, 0f, 0f);

        public static Alignment between(@Nullable ScaleAndPan first, @Nullable ScaleAndPan second) {
            if (first == null || second == null) return MATCH;
            return new Alignment(second.zoom / first.zoom, second.x - first.x, second.y - first.y);
        }

        // SSIV commits queued changes on draw. Never add deltas to the target's
        // last drawn state: several updates can arrive before a single draw.
        public float sync(@Nullable SubsamplingScaleImageView source,
                          @Nullable SubsamplingScaleImageView destination, boolean fromFirst) {
            ScaleAndPan current = capture(source);
            return current == null ? 0f : target(current, fromFirst).applyTo(destination);
        }

        ScaleAndPan target(ScaleAndPan source, boolean fromFirst) {
            if (this == MATCH) return source;
            return fromFirst
                    ? new ScaleAndPan(source.zoom * zoomFactor, source.x + dx, source.y + dy)
                    : new ScaleAndPan(source.zoom / zoomFactor, source.x - dx, source.y - dy);
        }
    }
}
