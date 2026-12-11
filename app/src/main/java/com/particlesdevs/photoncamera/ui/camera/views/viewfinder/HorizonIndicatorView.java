package com.particlesdevs.photoncamera.ui.camera.views.viewfinder;

import static java.lang.Math.abs;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.Surface;
import android.view.View;
import androidx.annotation.Nullable;

import com.particlesdevs.photoncamera.control.Gyro;

/**
 * A custom view that draws a rotating horizon line and orientation-aware target marks.
 * The orientation is now passed in from the outside to ensure it's always up-to-date.
 */
public class HorizonIndicatorView extends View {

    private final float density;
    private final Paint linePaint;
    private final Paint reticlePaint;
    private final Paint targetPaint;
    private final Paint pitchPaint;
    private float rollAngle = 0f;
    private float pitchAngle = 0f;
    private float yawAngle = 0f;
    private int currentDisplayRotation = Surface.ROTATION_0;
    private boolean isViewfinderMagnified = false;
    int offset = 350; // so that the focus loupe is not too close to the virtual horizon

    private Gyro gyro;

    private boolean isVisible = true;

    public HorizonIndicatorView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        linePaint = createStroke(2f, 245);
        targetPaint = createStroke(2f, 160);
        pitchPaint = new Paint(targetPaint);
        reticlePaint = createStroke(1.5f, 245);
    }

    private Paint createStroke(float widthDp, int alpha) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(widthDp * density);
        paint.setColor(Color.WHITE);
        paint.setAlpha(alpha);
        paint.setShadowLayer(1.5f * density, 0f, 0.5f * density, 0x80000000);
        return paint;
    }

    /**
     * Updates the angles for the horizon line from the sensor data.
     */
    public void updateAngles(float roll, float pitch, float yaw) {
        this.rollAngle = roll;
        this.pitchAngle = pitch;
        this.yawAngle = yaw;
        invalidate();
    }

    public void setGyro(Gyro gyro) {
        this.gyro = gyro;
    }

    public void setVisible(boolean visible) {
        this.isVisible = visible;
        invalidate();
    }

    public void updateFromGyro() {
        if (gyro != null) {
            updateAngles(gyro.getRoll(), gyro.getPitch(), gyro.getYaw());
            invalidate();
        }
    }

    /**
     * Updates the current display orientation from the outside.
     * @param rotation The display rotation value (e.g., Surface.ROTATION_90).
     */
    public void updateDisplayRotation(int rotation) {
        if (this.currentDisplayRotation != rotation) {
            this.currentDisplayRotation = rotation;
            invalidate();
        }
    }

    /**
     * Updates the state of the viewfinder magnifier.
     * @param isMagnified True if the viewfinder is currently magnified.
     */
    public void setViewfinderMagnified(boolean isMagnified) {
        if (this.isViewfinderMagnified != isMagnified) {
            this.isViewfinderMagnified = isMagnified;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (isVisible) {
            updateFromGyro();
            int centerX = getWidth() / 2;
            int centerY = getHeight() / 2;
        /*if (isViewfinderMagnified && PhotonCamera.getSettings().useAlternateLoupe) {
            centerY -= offset;
        }*/
            float lineHalf = 68f * density;
            float centerGap = 11f * density;
            float pitchDist = 2 * abs(pitchAngle);

            canvas.save();
            canvas.rotate(-rollAngle, centerX, centerY);
            // Fade the continuous guides as they converge on the center ring.
            float pitchHalf = lineHalf / 2;
            float fade = Math.min(1f, pitchDist / centerGap);
            pitchPaint.setAlpha(Math.round(targetPaint.getAlpha() * fade));
            canvas.drawLine(centerX - pitchHalf, centerY - pitchDist,
                    centerX + pitchHalf, centerY - pitchDist, pitchPaint);
            canvas.drawLine(centerX - pitchHalf, centerY + pitchDist,
                    centerX + pitchHalf, centerY + pitchDist, pitchPaint);
            drawSegments(canvas, centerX, centerY, centerGap, lineHalf, linePaint);
            canvas.restore();

            // Reference ticks follow the display, not the camera roll.
            float tickStart = lineHalf + 8f * density;
            float tickEnd = tickStart + 18f * density;
            canvas.save();
            canvas.rotate(currentDisplayRotation, centerX, centerY);
            drawSegments(canvas, centerX, centerY, tickStart, tickEnd, targetPaint);
            canvas.restore();

            canvas.drawCircle(centerX, centerY, 4.5f * density, reticlePaint);
        }
    }

    private static void drawSegments(Canvas canvas, float centerX, float y,
                                     float inner, float outer, Paint paint) {
        canvas.drawLine(centerX - outer, y, centerX - inner, y, paint);
        canvas.drawLine(centerX + inner, y, centerX + outer, y, paint);
    }
}
