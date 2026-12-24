package com.particlesdevs.photoncamera.ui.settings.custompreferences;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.view.ViewCompat;
import androidx.preference.PreferenceGroup;
import androidx.preference.PreferenceViewHolder;

import com.particlesdevs.photoncamera.R;

public class CollapsiblePreferenceGroup extends PreferenceGroup {
    private final SharedPreferences uiState;
    private final int collapseAtCount;
    private boolean searchActive;

    public CollapsiblePreferenceGroup(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public CollapsiblePreferenceGroup(Context context, int collapseAtCount) {
        this(context, null, collapseAtCount);
        setLayoutResource(R.layout.preference_category_collapsible);
    }

    private CollapsiblePreferenceGroup(Context context, AttributeSet attrs, int collapseAtCount) {
        super(context, attrs);
        this.collapseAtCount = collapseAtCount;
        // Keep disclosure state independent of per-lens camera settings.
        uiState = context.getSharedPreferences("settings_ui_state", Context.MODE_PRIVATE);
    }

    private boolean isExpanded() {
        return searchActive || uiState.getBoolean(getKey(), getPreferenceCount() < collapseAtCount);
    }

    public void setSearchActive(boolean active) {
        if (searchActive == active) return;
        searchActive = active;
        setSelectable(!active);
        notifyHierarchyChanged();
    }

    @Override
    protected boolean isOnSameScreenAsChildren() {
        return isExpanded();
    }

    @Override
    protected void onClick() {
        uiState.edit().putBoolean(getKey(), !isExpanded()).apply();
        notifyChanged();
        notifyHierarchyChanged();
    }

    @Override
    public void onBindViewHolder(@NonNull PreferenceViewHolder holder) {
        super.onBindViewHolder(holder);
        boolean expanded = isExpanded();
        View chevron = holder.findViewById(R.id.group_chevron);
        chevron.setVisibility(searchActive ? View.GONE : View.VISIBLE);
        chevron.setRotation(expanded ? 0f : 180f);
        ViewCompat.setAccessibilityHeading(holder.itemView, true);
        boolean advancedHeader = getContext().getString(R.string.pref_category_advanced_key).equals(getKey());
        int state = advancedHeader
                ? (expanded ? R.string.settings_group_expanded : R.string.settings_group_collapsed)
                : (expanded ? R.string.tunable_group_expanded : R.string.tunable_group_collapsed);
        ViewCompat.setStateDescription(holder.itemView, getContext().getString(state));
    }
}
