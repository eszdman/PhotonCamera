/*
 *
 *  PhotonCamera
 *  SettingsBarEntryView.java
 *  Copyright (C) 2020 - 2021  Vibhor Srivastava
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <https://www.gnu.org/licenses/>.
 * /
 */

package com.particlesdevs.photoncamera.ui.camera.views.settingsbar;

import android.content.Context;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.content.res.AppCompatResources;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.ui.camera.model.SettingsBarButtonModel;
import com.particlesdevs.photoncamera.ui.camera.model.SettingsBarEntryModel;
import com.particlesdevs.photoncamera.ui.camera.views.SelectorPillLayout;

import static android.view.Gravity.CENTER_VERTICAL;

public class SettingsBarEntryView extends LinearLayout {
    private final TextView titleTextView;
    private final TextView stateTextView;
    private final LinearLayout textContainer;
    private final SelectorPillLayout buttonStrip;
    private final Context context;

    public SettingsBarEntryView(Context context) {
        super(context);
        this.context = context;
        setPadding(dp(10), dp(8), dp(10), dp(8));
        setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setOrientation(HORIZONTAL);

        setGravity(CENTER_VERTICAL);
        textContainer = new LinearLayout(context);
        textContainer.setLayoutParams(new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        textContainer.setOrientation(VERTICAL);

        titleTextView = new TextView(context);
        titleTextView.setId(android.R.id.title);
        titleTextView.setGravity(CENTER_VERTICAL);
        titleTextView.setTextAlignment(TEXT_ALIGNMENT_VIEW_END);
        titleTextView.setTextAppearance(R.style.BoldTextWithShadow);
        titleTextView.setTextSize(13);

        stateTextView = new TextView(context);
        stateTextView.setId(android.R.id.summary);
        stateTextView.setGravity(CENTER_VERTICAL);
        stateTextView.setTextAlignment(TEXT_ALIGNMENT_VIEW_END);
        stateTextView.setTextColor(resolveThemeColor(context,
                R.attr.colorPrimary, 0xFFA8C7FA));
        LayoutParams textViewParam = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        textViewParam.setMargins(dp(2), dp(2), dp(2), dp(2));

        textContainer.addView(titleTextView, textViewParam);
        textContainer.addView(stateTextView, textViewParam);

        addView(textContainer);

        buttonStrip = new SelectorPillLayout(context);
        buttonStrip.setOrientation(HORIZONTAL);
        buttonStrip.setGravity(CENTER_VERTICAL);
        HorizontalScrollView options = new HorizontalScrollView(context);
        options.addView(buttonStrip);
        addView(options, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        // Compare intrinsic widths before LinearLayout distributes the remaining space.
        // A long translation or a five-option row can otherwise leave a one-letter column.
        int unspecified = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        textContainer.measure(unspecified, unspecified);
        buttonStrip.measure(unspecified, unspecified);
        int needed = getPaddingLeft() + textContainer.getMeasuredWidth()
                + buttonStrip.getMeasuredWidth() + getPaddingRight();
        boolean stack = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
                && needed > MeasureSpec.getSize(widthMeasureSpec);
        int orientation = stack ? VERTICAL : HORIZONTAL;
        if (getOrientation() != orientation) {
            setOrientation(orientation);
            textContainer.setLayoutParams(new LayoutParams(stack ? LayoutParams.MATCH_PARENT : 0,
                    LayoutParams.WRAP_CONTENT, stack ? 0 : 1));
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    public void setSettingsBarEntryModel(SettingsBarEntryModel entryModel) {
        titleTextView.setText(entryModel.getTitleStringId());
        // Guard: id 0 (unset state label) throws Resources$NotFoundException.
        if (entryModel.getStateTextStringId() != 0) {
            stateTextView.setText(entryModel.getStateTextStringId());
        }

        SettingsBarButtonModel[] buttonModels = entryModel.getSettingsBarButtonModels();
        int count = buttonModels == null ? 0 : buttonModels.length;
        // Reuse the option buttons instead of recreating them: the strip's
        // selection pill keeps its placement and slides to a new selection,
        // where a rebuilt row could only snap.
        while (buttonStrip.getChildCount() > count) {
            buttonStrip.removeViewAt(buttonStrip.getChildCount() - 1);
        }
        while (buttonStrip.getChildCount() < count) {
            buttonStrip.addView(newOptionButton(), optionButtonParams());
        }
        for (int i = 0; i < count; i++) {
            SettingsBarButtonModel buttonModel = buttonModels[i];
            ImageButton button = (ImageButton) buttonStrip.getChildAt(i);
            button.setId(buttonModel.getId());
            button.setImageResource(buttonModel.getButtonDrawableId());
            button.setContentDescription(context.getText(buttonModel.getButtonStateNameStringId()));
            button.setOnClickListener(buttonModel.getButtonClickListener());
            button.setSelected(buttonModel.isSelected());
        }
        refreshSelection();
    }

    /**
     * Re-syncs the selection pill after in-place selected-state updates (an
     * option tap updates the models without rebuilding the views).
     */
    public void refreshSelection() {
        buttonStrip.refreshSelection();
    }

    /** One option button, styled once; id, icon and state follow the model. */
    private ImageButton newOptionButton() {
        ImageButton button = new ImageButton(context);
        button.setImageTintList(AppCompatResources.getColorStateList(context, R.color.cam_icon_tint));
        // No per-button highlight: the strip's sliding pill is the selection and
        // the icon tint follows the selected state. CENTER_INSIDE preserves
        // each drawable's native size, including icons larger than 24dp.
        button.setBackground(null);
        button.setPadding(0, 0, 0, 0);
        button.setCropToPadding(false);
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        return button;
    }

    private LayoutParams optionButtonParams() {
        return new LayoutParams(dp(48), dp(48));
    }

    private int dp(float f) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, f, getContext().getResources().getDisplayMetrics());
    }

    /**
     * Resolves a theme attribute to a color, falling back to a fixed value so
     * a lookup can never crash inflation or binding.
     */
    private static int resolveThemeColor(Context context, int attrRes, int fallback) {
        TypedValue value = new TypedValue();
        if (context.getTheme().resolveAttribute(attrRes, value, true)
                && value.type >= TypedValue.TYPE_FIRST_COLOR_INT
                && value.type <= TypedValue.TYPE_LAST_COLOR_INT) {
            return value.data;
        }
        return fallback;
    }

}
