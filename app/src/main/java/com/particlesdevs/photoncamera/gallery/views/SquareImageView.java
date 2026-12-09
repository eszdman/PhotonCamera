package com.particlesdevs.photoncamera.gallery.views;

import android.content.Context;
import android.util.AttributeSet;
import androidx.appcompat.widget.AppCompatImageView;

public class SquareImageView extends AppCompatImageView {
    public SquareImageView(Context context) {
        super(context);
    }

    public SquareImageView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public SquareImageView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        int width = getMeasuredWidth();
        setMeasuredDimension(width, resolveHeight(width, MeasureSpec.getSize(heightMeasureSpec),
                MeasureSpec.getMode(heightMeasureSpec)));
    }

    // GridLayoutManager equalizes row heights after distributing integer column
    // widths. Honor that exact height rather than exposing a one-pixel card strip.
    static int resolveHeight(int width, int heightSize, int heightMode) {
        if (heightMode == MeasureSpec.EXACTLY) return heightSize;
        if (heightMode == MeasureSpec.AT_MOST) return Math.min(width, heightSize);
        return width;
    }
}