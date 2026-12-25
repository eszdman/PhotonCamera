package com.particlesdevs.photoncamera.ui.guide;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.AttributeSet;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.imageview.ShapeableImageView;
import com.particlesdevs.photoncamera.R;

/** Draw the same themed numbers as the instructions without tinting the photograph. */
public final class GuideImageView extends ShapeableImageView {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int fill = MaterialColors.getColor(this, R.attr.colorPrimary);
    private final int ink = MaterialColors.getColor(this, R.attr.colorOnPrimary);
    private int[] markers;

    public GuideImageView(Context context, AttributeSet attrs) {
        super(context, attrs);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(13);
    }

    void setIllustration(int resource, int[] markers) {
        this.markers = markers;
        setImageResource(resource);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (markers == null) return;
        // Each Penpot illustration is a 360 × 264 frame exported at 3x.
        canvas.save();
        canvas.scale(getWidth() / 360f, getHeight() / 264f);
        float baseline = -(paint.ascent() + paint.descent()) / 2;
        for (int i = 0; i < markers.length; i += 2) {
            int x = markers[i], y = markers[i + 1];
            paint.setColor(ink);
            canvas.drawCircle(x, y, 13f, paint);
            paint.setColor(fill);
            canvas.drawCircle(x, y, 11.25f, paint);
            paint.setColor(ink);
            canvas.drawText(Integer.toString(1 + i / 2), x, y + baseline, paint);
        }
        canvas.restore();
    }
}
