package com.particlesdevs.photoncamera.ui.camera;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;

import androidx.constraintlayout.widget.ConstraintLayout;
import androidx.constraintlayout.widget.Guideline;

import com.particlesdevs.photoncamera.R;

/** Positions the camera chrome using the window and the controls' intrinsic sizes. */
public class CameraControlsLayout extends ConstraintLayout {
    public CameraControlsLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);

        View reference = findViewById(R.id.dummy_reference_view);
        View rows = findViewById(R.id.layout_bottombar);
        View toggle = findViewById(R.id.open_close_manual);
        Guideline boundary = findViewById(R.id.bottom_controls_boundary);
        LayoutParams toggleParams = (LayoutParams) toggle.getLayoutParams();
        LayoutParams rowsParams = (LayoutParams) rows.getLayoutParams();
        LayoutParams shutterRow = (LayoutParams) rows.findViewById(R.id.bottom_buttons).getLayoutParams();

        // Both the reference and the guideline start in camera-container coordinates.
        // The rows are wrap_content, so this is their natural height even if the
        // space remaining below the aspect-ratio reference would have clipped them.
        int height = getMeasuredHeight();
        int preferredStrip = height - reference.getMeasuredHeight();
        int rowsHeight = rows.getMeasuredHeight();
        int toggleSpace = toggleParams.topMargin + toggle.getMeasuredHeight();
        int slack = preferredStrip - rowsHeight;
        boolean compact = slack < 0 || slack / 2 + shutterRow.topMargin < toggleSpace;
        int strip = compact ? Math.min(height, Math.max(preferredStrip, rowsHeight + toggleSpace))
                : preferredStrip;
        int toggleAnchor = compact ? R.id.bottom_controls_boundary : R.id.layout_viewfinder;
        float rowsBias = compact ? 1f : 0.5f;

        boolean changed = false;
        if (((LayoutParams) boundary.getLayoutParams()).guideEnd != strip) {
            boundary.setGuidelineEnd(strip);
            changed = true;
        }
        if (rowsParams.verticalBias != rowsBias) {
            rowsParams.verticalBias = rowsBias;
            rows.setLayoutParams(rowsParams);
            changed = true;
        }
        if (toggleParams.topToBottom != toggleAnchor) {
            toggleParams.topToBottom = toggleAnchor;
            toggle.setLayoutParams(toggleParams);
            changed = true;
        }
        // Resolve updated constraints before this frame is laid out (including the
        // first frame after entering/exiting a floating window).
        if (changed) super.onMeasure(widthSpec, heightSpec);
    }
}
