package com.particlesdevs.photoncamera.ui.guide;

import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.graphics.ColorUtils;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.app.base.BaseActivity;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;

/** Startup walkthrough. Back leaves the startup choice unchanged, as does a Settings replay. */
public final class UserGuideActivity extends BaseActivity {
    public static final String EXTRA_REPLAY = "replay";
    private static final String STATE_UNLOCK_AT = "unlock_at";
    private static final long SKIP_DELAY_MS = 5000;

    private record Page(int section, int titleAndControls, int illustration, int... markers) {}
    private static final Page[] PAGES = {
            new Page(R.string.guide_camera, R.array.guide_capture, R.drawable.guide_capture,
                    45, 175, 149, 174, 263, 175),
            new Page(R.string.guide_camera, R.array.guide_frame, R.drawable.guide_frame,
                    23, 29, 41, 84, 300, 198),
            new Page(R.string.guide_camera, R.array.guide_manual, R.drawable.guide_manual,
                    148, 242, 86, 147, 181, 56),
            new Page(R.string.guide_camera, R.array.guide_double_wheel, R.drawable.guide_double_wheel,
                    212, 153, 181, 56, 85, 205),
            new Page(R.string.guide_camera, R.array.guide_craw, R.drawable.guide_craw,
                    49, 73, 46, 178, 46, 226),
            new Page(R.string.guide_camera, R.array.guide_speed, R.drawable.guide_speed,
                    277, 27, 315, 85, 288, 192),
            new Page(R.string.guide_gallery, R.array.guide_viewer, R.drawable.guide_viewer,
                    130, 102, 243, 23, 25, 190),
            new Page(R.string.guide_gallery, R.array.guide_library, R.drawable.guide_library,
                    193, 25, 56, 108, 277, 199),
            new Page(R.string.guide_gallery, R.array.guide_batch, R.drawable.guide_batch,
                    133, 72, 245, 27, 247, 195)
    };

    private ViewPager2 pager;
    private MaterialButton next, skip;
    private int accent;
    private boolean replay;
    private long unlockAt;
    private final Runnable tick = this::updateCountdown;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        getDelegate().setLocalNightMode(PreferenceKeys.getThemeValue());
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_user_guide);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.guide_root), (root, insets) -> {
            Insets safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            int side = Math.max(0, dp(getResources().getConfiguration().screenWidthDp - 480) / 2);
            root.setPadding(Math.max(side, safe.left), Math.max(dp(24), safe.top), Math.max(side, safe.right), safe.bottom);
            return insets;
        });
        replay = getIntent().getBooleanExtra(EXTRA_REPLAY, false);
        unlockAt = savedInstanceState == null ? SystemClock.elapsedRealtime() + SKIP_DELAY_MS
                : savedInstanceState.getLong(STATE_UNLOCK_AT);
        pager = findViewById(R.id.guide_pager);
        next = findViewById(R.id.guide_next);
        skip = findViewById(R.id.guide_skip);
        // Fixed accents such as White can disappear on a light Settings surface.
        int primary = MaterialColors.getColor(skip, R.attr.colorPrimary);
        int background = MaterialColors.getColor(skip, android.R.attr.colorBackground);
        accent = ColorUtils.calculateContrast(primary, background) >= 4.5
                ? primary : MaterialColors.getColor(skip, R.attr.colorOnSurface);
        skip.setTextColor(accent);
        findViewById(R.id.guide_back).setOnClickListener(v -> pager.setCurrentItem(pager.getCurrentItem() - 1));
        next.setOnClickListener(v -> {
            if (isLastPage()) dismissGuide();
            else pager.setCurrentItem(pager.getCurrentItem() + 1);
        });
        skip.setOnClickListener(v -> dismissGuide());
        pager.setAdapter(new GuideAdapter());
        pager.registerOnPageChangeCallback(new ViewPager2.OnPageChangeCallback() {
            @Override public void onPageSelected(int position) {
                updateNavigation();
            }
        });
        updateNavigation();
    }

    private boolean isLastPage() {
        return pager.getCurrentItem() == PAGES.length - 1;
    }

    private void dismissGuide() {
        if (!replay) {
            if (SystemClock.elapsedRealtime() < unlockAt) return;
            UserGuidePreferences.skip(this);
        }
        finish();
    }

    @Override protected void onStart() {
        super.onStart();
        updateCountdown();
    }

    @Override protected void onStop() {
        skip.removeCallbacks(tick);
        super.onStop();
    }

    @Override protected void onSaveInstanceState(@NonNull Bundle outState) {
        outState.putLong(STATE_UNLOCK_AT, unlockAt);
        super.onSaveInstanceState(outState);
    }

    // One monotonic deadline for the entire guide, not one timer per slide.
    private void updateCountdown() {
        long remaining = unlockAt - SystemClock.elapsedRealtime();
        updateDismissButton(remaining);
        if (!replay && remaining > 0) skip.postDelayed(tick, (remaining - 1) % 1000 + 1);
    }

    private void updateNavigation() {
        boolean last = isLastPage();
        findViewById(R.id.guide_back).setVisibility(pager.getCurrentItem() == 0 ? View.GONE : View.VISIBLE);
        findViewById(R.id.guide_hint).setVisibility(!replay && !last ? View.VISIBLE : View.GONE);
        findViewById(R.id.guide_last_hint).setVisibility(!replay && last ? View.VISIBLE : View.GONE);
        skip.setVisibility(last ? View.GONE : View.VISIBLE);
        next.setIconResource(last ? 0 : R.drawable.guide_forward);
        if (!last) {
            next.setEnabled(true);
            next.setAlpha(1f);
            next.setText(R.string.guide_next);
        }
        updateDismissButton(unlockAt - SystemClock.elapsedRealtime());
    }

    private void updateDismissButton(long remaining) {
        MaterialButton dismiss = isLastPage() ? next : skip;
        long seconds = replay ? 0 : (remaining + 999) / 1000;
        dismiss.setEnabled(seconds <= 0);
        dismiss.setAlpha(seconds > 0 ? 0.65f : 1f);
        dismiss.setText(seconds > 0 ? getString(R.string.guide_countdown, seconds)
                : getString(replay ? R.string.close : R.string.guide_skip));
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class GuideHolder extends RecyclerView.ViewHolder {
        final View[] rows = new View[3];

        GuideHolder(View page) {
            super(page);
            LinearLayout content = page.findViewById(R.id.guide_content);
            LayoutInflater inflater = LayoutInflater.from(page.getContext());
            for (int i = 0; i < rows.length; i++) {
                rows[i] = inflater.inflate(R.layout.item_guide_control, content, false);
                ((TextView) rows[i].findViewById(R.id.guide_number)).setText(Integer.toString(i + 1));
                content.addView(rows[i]);
            }
        }
    }

    private final class GuideAdapter extends RecyclerView.Adapter<GuideHolder> {
        @Override public int getItemCount() { return PAGES.length; }

        @NonNull @Override
        public GuideHolder onCreateViewHolder(@NonNull ViewGroup parent, int type) {
            LayoutInflater inflater = getLayoutInflater();
            View page = inflater.inflate(R.layout.page_user_guide, parent, false);
            ViewCompat.setAccessibilityHeading(page.findViewById(R.id.guide_title), true);
            TextView section = page.findViewById(R.id.guide_section);
            section.setTextColor(accent);
            section.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(accent));
            LinearLayout steps = page.findViewById(R.id.guide_steps);
            for (int i = 0; i < PAGES.length; i++) {
                View step = new View(parent.getContext());
                GradientDrawable bar = new GradientDrawable();
                bar.setCornerRadius(dp(2));
                bar.setColor(accent);
                step.setBackground(bar);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(7), dp(4));
                params.setMarginStart(dp(3));
                steps.addView(step, params);
            }
            return new GuideHolder(page);
        }

        @Override public void onBindViewHolder(@NonNull GuideHolder holder, int position) {
            Page page = PAGES[position];
            String[] copy = getResources().getStringArray(page.titleAndControls);
            View root = holder.itemView;
            root.scrollTo(0, 0);
            ((TextView) root.findViewById(R.id.guide_section)).setText(page.section);
            ((TextView) root.findViewById(R.id.guide_count)).setText(getString(R.string.guide_progress, position + 1, PAGES.length));
            ((TextView) root.findViewById(R.id.guide_title)).setText(copy[0]);
            GuideImageView art = root.findViewById(R.id.guide_art);
            art.setIllustration(page.illustration, page.markers);
            LinearLayout steps = root.findViewById(R.id.guide_steps);
            for (int i = 0; i < PAGES.length; i++) steps.getChildAt(i).setAlpha(i <= position ? 1f : 0.25f);
            for (int i = 0; i < holder.rows.length; i++) {
                View row = holder.rows[i];
                ((TextView) row.findViewById(R.id.guide_control)).setText(copy[1 + 2 * i]);
                ((TextView) row.findViewById(R.id.guide_description)).setText(copy[2 + 2 * i]);
            }
        }
    }
}
