package com.particlesdevs.photoncamera.gallery.ui.fragments;

import android.app.Activity;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.MimeTypeMap;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.OneShotPreDrawListener;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.particlesdevs.photoncamera.util.BlurSupport;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.navigation.NavController;
import androidx.navigation.Navigation;
import androidx.navigation.fragment.NavHostFragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.transition.ChangeBounds;
import androidx.transition.TransitionManager;
import androidx.viewpager2.widget.ViewPager2;

import com.bumptech.glide.Glide;
import com.bumptech.glide.RequestManager;
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.circularbarlib.util.Motion;
import com.particlesdevs.photoncamera.control.Vibration;
import com.particlesdevs.photoncamera.databinding.FragmentGalleryImageViewerBinding;
import com.particlesdevs.photoncamera.gallery.adapters.ImageAdapter;
import com.particlesdevs.photoncamera.gallery.adapters.ImageGridAdapter;
import com.particlesdevs.photoncamera.gallery.compare.SSIVListener;
import com.particlesdevs.photoncamera.gallery.files.GalleryFileOperations;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.helper.Constants;
import com.particlesdevs.photoncamera.gallery.helper.GalleryShare;
import com.particlesdevs.photoncamera.gallery.helper.UltraHdrGalleryUtil;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.ui.DeleteFeedback;
import com.particlesdevs.photoncamera.gallery.viewmodel.ExifDialogViewModel;
import com.particlesdevs.photoncamera.gallery.viewmodel.GalleryViewModel;
import com.particlesdevs.photoncamera.gallery.views.CustomSSIV;
import com.particlesdevs.photoncamera.gallery.views.ExifBackdropView;
import com.particlesdevs.photoncamera.processing.ImagePath;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.util.SystemBarsHelper;

import org.apache.commons.io.FileUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class ImageViewerFragment extends Fragment
        implements ImageAdapter.HdrStateListener, ImageAdapter.P3StateListener {
    private List<GalleryItem> galleryItems=new ArrayList<>(0);
    private ExifDialogViewModel exifDialogViewModel;
    private ViewPager2 viewPager;
    private RecyclerView linearRecyclerView;
    private ImageAdapter adapter;
    private ImageGridAdapter linearGridAdapter;
    private NavController navController;
    private FragmentGalleryImageViewerBinding fragmentGalleryImageViewerBinding;
    private boolean isExifVisible;
    /** Whether the scrollable EXIF description inside the panel is expanded. */
    private boolean isDescriptionExpanded;
    /**
     * Clock animating alongside the panel's bounds toggle so the backdrop
     * snapshot can be recaptured while the panel grows or shrinks.
     */
    private ValueAnimator descriptionBlurClock;
    /** Blur radius applied to the EXIF panel backdrop, in dp. */
    private static final float EXIF_BLUR_RADIUS_DP = 32f;
    /** 40% dark scrim blended into the backdrop for text legibility. */
    private static final int EXIF_BLUR_SCRIM = 0x66121417;
    /** Retry cadence while the page's preview bitmap is still decoding. */
    private static final long EXIF_BLUR_RETRY_MS = 120L;
    private static final int EXIF_BLUR_MAX_RETRIES = 10;
    private static final long EXIF_BLUR_REANCHOR_MS = 800L;
    /**
     * Rounded-corner mask applied *after* the GPU blur. Only RenderEffect chains
     * can mask after a blur without smearing the content back into the corners.
     */
    private static final String EXIF_MASK_AGSL =
            "uniform shader content;\n" +
            "uniform float2 size;\n" +
            "uniform float radius;\n" +
            "uniform half4 scrim;\n" +
            "half4 main(float2 coord) {\n" +
            "    float2 halfSize = size * 0.5;\n" +
            "    float2 d = abs(coord - halfSize) - max(halfSize - radius, float2(0.0));\n" +
            "    float dist = length(max(d, float2(0.0))) + min(max(d.x, d.y), 0.0) - radius;\n" +
            "    float mask = 1.0 - smoothstep(-1.0, 1.0, dist);\n" +
            "    half4 c = content.eval(coord);\n" +
            "    half3 frosted = mix(c.rgb, scrim.rgb, scrim.a);\n" +
            "    return half4(frosted * mask, mask);\n" +
            "}\n";

    private RuntimeShader exifMaskShader;
    private RenderEffect exifBackdropEffect;
    private int exifEffectWidth;
    private int exifEffectHeight;
    /** True once the transparent panel background has replaced the opening scrim. */
    private boolean exifBackdropShown;
    /** Retries while the page's preview bitmap is still decoding. */
    private int exifBlurRetries;
    private final Handler exifBlurHandler = new Handler(Looper.getMainLooper());
    private final Runnable exifBlurShowRunnable = this::showExifBackdrop;
    private final Runnable exifBlurSettleRunnable = this::reanchorExifBackdrop;
    /** Tracking state: the SSIV whose pan/zoom the backdrop follows. */
    private CustomSSIV exifTrackSsiv;
    private final PointF exifTrackAnchorSrc = new PointF();
    private final PointF exifTrackAnchorView = new PointF();
    private final PointF exifTrackPivot = new PointF();
    private float exifTrackBaseScale = 1f;
    /** Base placement matrix (panel-local). */
    private final Matrix exifBaseMatrix = new Matrix();
    private final Matrix exifWorkMatrix = new Matrix();
    private float exifBackdropBmpW;
    private float exifBackdropBmpH;
    private int exifPanelW;
    private int exifPanelH;
    private final int[] exifPanelLocation = new int[2];
    private final int[] exifSsivLocation = new int[2];
    private String mode;
    private int seek_position = 0;
    private int lastHdrPosition = -1;
    private int deferredReleasePos = -1;
    private SSIVListener ssivListener = new SSIVListener() {
        @Override public void onScaleChanged(float newScale, int origin) {
            updateScaleText();
            if (origin == SubsamplingScaleImageView.ORIGIN_DOUBLE_TAP_ZOOM && vibration != null) {
                vibration.zoomDetent();
            }
            if (viewPager != null) {
                CustomSSIV cur = getCurrentSSIV();
                if (cur != null && cur.isReady()) {
                    boolean zoomed = cur.getScale() > cur.getMinScale() + 0.02f;
                    viewPager.setUserInputEnabled(!zoomed);
                } else if (viewPager != null) {
                    viewPager.setUserInputEnabled(true);
                }
            }
            updateExifBackdropTransform();
        }
        @Override public void onCenterChanged(PointF newCenter, int origin) {
            updateExifBackdropTransform();
        }
        @Override public void onTouched(int id) {}
    };
    private Uri launchPreviewUri;
    private GalleryItem captionItem;
    private RequestManager imageRequests;
    private static final String PENDING_DELETE_URI = "pending_delete_uri";
    private String pendingDeleteUri;
    private TextView deleteFeedback;
    // Use the same queue to schedule and cancel the fade, even after the view detaches.
    private final Handler deleteFeedbackHandler = new Handler(Looper.getMainLooper());
    private final Runnable hideDeleteFeedback = () -> {
        TextView bubble = deleteFeedback;
        if (bubble == null) return;
        bubble.animate().alpha(0f).setDuration(Motion.durationShort2(bubble.getContext()))
                .withEndAction(() -> bubble.setVisibility(View.GONE)).start();
    };
    /**
     * Gallery chrome (top/bottom controls) state for photo pages. Video pages
     * always hide it so only the player controls show; swiping back to a
     * photo restores this value.
     */
    private boolean galleryChromeVisible;
    private GalleryViewModel viewModel;
    private Vibration vibration;
    private ViewPager2.OnPageChangeCallback pageCallback;
    // Wait for a swipe to settle before starting histogram analysis.
    private final Runnable histogramUpdate = () -> {
        if (!isAdded() || !fragmentGalleryImageViewerBinding.getExifDialogVisible()) return;
        int position = viewPager.getCurrentItem();
        if (galleryItems != null && position < galleryItems.size()) {
            exifDialogViewModel.updateHistogramView(galleryItems.get(position).getFile());
        }
    };

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        com.particlesdevs.photoncamera.gallery.helper.GalleryTransitions.configure(this);
        androidx.core.app.SharedElementCallback mapping = new androidx.core.app.SharedElementCallback() {
            @Override public void onMapSharedElements(List<String> names, java.util.Map<String, View> elements) {
                if (names.isEmpty() || viewPager == null) return;
                elements.clear();
                elements.put(names.get(0), viewPager);
            }
        };
        setEnterSharedElementCallback(mapping);
        setExitSharedElementCallback(mapping);
        Bundle args = getArguments();
        if (args != null) {
            mode = args.getString(Constants.MODE_KEY);
            seek_position = args.getInt(Constants.IMAGE_POSITION_KEY, 0);
        }
        if (savedInstanceState != null) {
            seek_position = savedInstanceState.getInt(Constants.IMAGE_POSITION_KEY, seek_position);
            pendingDeleteUri = savedInstanceState.getString(PENDING_DELETE_URI);
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(PENDING_DELETE_URI, pendingDeleteUri);
        if (viewPager != null) outState.putInt(Constants.IMAGE_POSITION_KEY, viewPager.getCurrentItem());
        else outState.putInt(Constants.IMAGE_POSITION_KEY, seek_position);
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        postponeEnterTransition(1000, java.util.concurrent.TimeUnit.MILLISECONDS);
        fragmentGalleryImageViewerBinding = DataBindingUtil.inflate(inflater, R.layout.fragment_gallery_image_viewer, container, false);
        viewModel = new ViewModelProvider(requireActivity()).get(GalleryViewModel.class);
        initialiseDataMembers();
        if (fragmentGalleryImageViewerBinding.hdrToggleText != null) {
            fragmentGalleryImageViewerBinding.hdrToggleText.setOnClickListener(this::onHdrToggleClicked);
        }
        setClickListeners();
        return fragmentGalleryImageViewerBinding.getRoot();
    }

    @Override
    public void onDestroyView() {
        deleteFeedbackHandler.removeCallbacks(hideDeleteFeedback);
        if (deleteFeedback != null) {
            deleteFeedback.animate().cancel();
            deleteFeedback = null;
        }
        clearLaunchPreview();
        super.onDestroyView();
        if (viewPager != null) {
            viewPager.removeCallbacks(histogramUpdate);
        }
        if (adapter != null) adapter.releaseVideoPlayer();
        if (descriptionBlurClock != null) {
            ValueAnimator clock = descriptionBlurClock;
            descriptionBlurClock = null;
            clock.cancel();
        }
        exifBlurHandler.removeCallbacks(exifBlurShowRunnable);
        exifBlurHandler.removeCallbacks(exifBlurSettleRunnable);
        clearExifBlur();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (viewPager != null && pageCallback != null) {
            viewPager.unregisterOnPageChangeCallback(pageCallback);
        }
        fragmentGalleryImageViewerBinding = null;
    }

    private void initialiseDataMembers() {
        viewPager = fragmentGalleryImageViewerBinding.viewPager;
        androidx.core.view.ViewCompat.setTransitionName(viewPager,
                com.particlesdevs.photoncamera.gallery.helper.GalleryTransitions.PHOTO);
        linearRecyclerView = fragmentGalleryImageViewerBinding.bottomControlsContainer.scrollingGalleryView;
        exifDialogViewModel = new ViewModelProvider(this).get(ExifDialogViewModel.class);
        fragmentGalleryImageViewerBinding.exifLayout.setExifmodel(exifDialogViewModel.getExifDataModel());
        fragmentGalleryImageViewerBinding.setExifmodel(exifDialogViewModel.getExifDataModel());
        navController = NavHostFragment.findNavController(this);
        // The panel is wrap_content: the EXIF text and histogram bind
        // asynchronously and resize it after the panel is shown. Re-fit the
        // backdrop whenever the panel settles at a new size so the rounded
        // mask matches the final geometry.
        fragmentGalleryImageViewerBinding.exifLayout.getRoot().addOnLayoutChangeListener(
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                    if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                        scheduleExifBlurShow();
                    }
                });
        imageRequests = Glide.with(this);
        if (!isCompareMode()) {
            Intent intent = requireActivity().getIntent();
            launchPreviewUri = androidx.core.content.IntentCompat.getParcelableExtra(intent, Constants.CAMERA_THUMB_URI, Uri.class);
            String caption = intent.getStringExtra(Constants.CAMERA_THUMB_CAPTION);
            intent.removeExtra(Constants.CAMERA_THUMB_URI);
            intent.removeExtra(Constants.CAMERA_THUMB_CAPTION);
            if (launchPreviewUri != null) {
                exifDialogViewModel.getExifDataModel().setMiniText(caption);
                fragmentGalleryImageViewerBinding.setMiniExifVisible(true);
                fragmentGalleryImageViewerBinding.executePendingBindings();
                ImageView preview = fragmentGalleryImageViewerBinding.launchPreview;
                preview.setVisibility(View.VISIBLE);
                // Reuse the camera button's active Glide resource while the folder scan runs.
                imageRequests.asBitmap().load(launchPreviewUri).override(200).dontTransform()
                        .onlyRetrieveFromCache(true).into(preview);
            }
        }
        viewModel.getCurrentFolderImages().observe(getViewLifecycleOwner(),this::initImageAdapter);
    }

    private void clearLaunchPreview() {
        if (launchPreviewUri == null) return;
        launchPreviewUri = null;
        ImageView preview = fragmentGalleryImageViewerBinding.launchPreview;
        preview.setVisibility(View.GONE);
        imageRequests.clear(preview);
    }

    private void initImageAdapter(List<GalleryItem> galleryItems) {
        if (galleryItems != null) {
            // A new render sorts ahead of its RAW; retain the viewed item, not its old index.
            if (this.galleryItems != galleryItems && seek_position >= 0 && seek_position < this.galleryItems.size()) {
                Uri selectedUri = this.galleryItems.get(seek_position).getFile().getFileUri();
                for (int i = 0; i < galleryItems.size(); i++) {
                    if (selectedUri != null && selectedUri.equals(galleryItems.get(i).getFile().getFileUri())) {
                        seek_position = i;
                        break;
                    }
                }
            }
            this.galleryItems = galleryItems;
            if (seek_position >= galleryItems.size()) seek_position = Math.max(0, galleryItems.size()-1);
            if (seek_position < 0) seek_position = 0;
            if (launchPreviewUri != null) {
                GalleryItem first = galleryItems.isEmpty() ? null : galleryItems.get(seek_position);
                if (first == null || !(launchPreviewUri.equals(first.getFile().getFileUri())
                        || ("file".equals(launchPreviewUri.getScheme())
                        && launchPreviewUri.getPath().equals(first.getFile().getAbsolutePath())))) {
                    clearLaunchPreview();
                    exifDialogViewModel.getExifDataModel().setMiniText(null);
                } else if (exifDialogViewModel.getExifDataModel().getMiniText() != null) {
                    captionItem = first;
                }
            }
            adapter = new ImageAdapter(this.galleryItems);
            adapter.setImageLoader(requireContext(), imageRequests);
            adapter.setVideoPlaybackListener(ImageViewerFragment.this::onVideoPlayingChanged);
            adapter.setImageViewClickListener(ImageViewerFragment.this::onImageViewClicked);
            adapter.setHdrStateListener(this);
            adapter.setP3StateListener(this);
            if (ssivListener != null) adapter.setSsivListener(ssivListener);
            adapter.setImageEventListener(new SubsamplingScaleImageView.DefaultOnImageEventListener() {
                @Override public void onReady() {
                    CustomSSIV current = getCurrentSSIV();
                    if (current != null && current.isReady()) {
                        OneShotPreDrawListener.add(viewPager, ImageViewerFragment.this::startPostponedEnterTransition);
                    }
                    if (launchPreviewUri != null) {
                        CustomSSIV page = getCurrentSSIV();
                        if (page != null && page.isReady()) {
                            // Ready can fire before the first draw. Retire the camera thumbnail
                            // on the following frame, after this page has painted over it.
                            OneShotPreDrawListener.add(page, () -> page.postOnAnimation(() -> {
                                if (launchPreviewUri != null && page == getCurrentSSIV() && page.isReady()) {
                                    clearLaunchPreview();
                                }
                            }));
                        }
                    }
                    updateScaleText();
                    if (isCurrentArchive()) updateMiniExifVisibility();
                    if (isCompareMode() && ssivListener != null) ssivListener.onImageReady();
                    // The image just became ready: (re)anchor the backdrop tracking
                    // if it was set up before the SSIV could map coordinates.
                    scheduleExifBlurShow();
                }
            });
            viewPager.setAdapter(adapter);
            initLinearRecyclerAdapter(galleryItems);
            viewPager.setCurrentItem(seek_position, false);
            rememberTransitionImage(seek_position);
            viewPager.post(() -> updateChromeForPosition(seek_position));
            // Eagerly preload previews for the window so neighbor pages show a placeholder (no black).
            adapter.preloadPreviews(seek_position);
            linearRecyclerView.post(() -> linearRecyclerView.scrollToPosition(seek_position));
            viewPager.post(() -> onPageHdrSelected(seek_position));
        }
    }

    private void initLinearRecyclerAdapter(List<GalleryItem> galleryItems) {
        if (galleryItems != null) {
            linearGridAdapter = new ImageGridAdapter(galleryItems, Constants.GALLERY_ITEM_TYPE_LINEAR);
            fragmentGalleryImageViewerBinding.bottomControlsContainer.scrollingGalleryView.setAdapter(linearGridAdapter);
            linearGridAdapter.setGridAdapterCallback(new ImageGridAdapter.GridAdapterCallback() {
                @Override public void onItemClicked(int position, View view, GalleryItem galleryItem) {
                    seek_position = position;
                    viewPager.setCurrentItem(position, true);
                    LinearLayoutManager lm = (LinearLayoutManager) linearRecyclerView.getLayoutManager();
                    if (lm != null) {
                        int avg = (lm.findFirstCompletelyVisibleItemPosition() + (lm.findFirstCompletelyVisibleItemPosition() + 1) +
                                lm.findLastCompletelyVisibleItemPosition()) / 3;
                        if (position > avg) linearRecyclerView.smoothScrollToPosition(position + 1);
                        else if (position != 0) linearRecyclerView.smoothScrollToPosition(position - 1);
                        else linearRecyclerView.smoothScrollToPosition(0);
                    }
                }
                @Override public void onImageSelectionChanged(int num) {}
                @Override public void onImageSelectionStopped() {}
            });
        }
    }

    private void setClickListeners() {
        fragmentGalleryImageViewerBinding.bottomControlsContainer.setOnShare(this::onShareButtonClick);
        fragmentGalleryImageViewerBinding.bottomControlsContainer.setOnDelete(this::onDeleteButtonClick);
        fragmentGalleryImageViewerBinding.bottomControlsContainer.setOnExif(this::onExifButtonClick);
        fragmentGalleryImageViewerBinding.bottomControlsContainer.setOnShare(this::onShareButtonClick);
        fragmentGalleryImageViewerBinding.bottomControlsContainer.setOnEdit(this::onEditButtonClick);
        fragmentGalleryImageViewerBinding.topControlsContainer.setOnGallery(this::onGalleryButtonClick);
        fragmentGalleryImageViewerBinding.topControlsContainer.setOnBack(this::onBack);
        fragmentGalleryImageViewerBinding.topControlsContainer.setOnQuickCompare(this::onQuickCompare);
        fragmentGalleryImageViewerBinding.exifLayout.setDescriptionExpanded(isDescriptionExpanded);
        updateDescriptionToggleUi();
        fragmentGalleryImageViewerBinding.exifLayout.exifDescriptionToggle.setOnClickListener(this::onDescriptionToggleClicked);
        fragmentGalleryImageViewerBinding.setOnclickempty(this::onEmptyViewClicked);
    }

    @Override
    public void onViewCreated(@NonNull View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        deleteFeedback = view.findViewById(R.id.viewer_delete_feedback);
        vibration = PhotonCamera.getVibration();
        // Keep bottom controls above the transparent navigation bar.
        // The photo pager itself stays full-bleed behind it.
        View bottomControls = view.findViewById(R.id.bottom_controls_container);
        if (bottomControls != null) {
            SystemBarsHelper.padBottomForNavBar(bottomControls);
        }
        View miniExif = view.findViewById(R.id.mini_exif_container);
        if (miniExif != null) {
            SystemBarsHelper.padBottomForNavBar(miniExif);
        }
        viewPager.setPageTransformer(null);
        // D: O(viewport) ~10-12 MB per page at 160dpi; keep baseline low on 4GB: offscreen=1 and cache=1 (was 2/2).
        // Still pre-warms ±1 tile via preview placeholder, without extra native tile retention.
        viewPager.setOffscreenPageLimit(1);
        viewPager.setUserInputEnabled(true);
        try {
            RecyclerView rv = (RecyclerView) viewPager.getChildAt(0);
            if (rv != null) {
                // A photo page must be opaque on its first draw over the launch thumbnail.
                rv.setItemAnimator(null);
                rv.setHasFixedSize(true);
                rv.setItemViewCacheSize(1);
            }
        } catch (Exception ignored) {}
        pageCallback = new ViewPager2.OnPageChangeCallback() {
            @Override public void onPageSelected(int position) {
                if (position != seek_position) clearLaunchPreview();
                seek_position = position;
                // Swipes must update the return tile just like opening a photo does.
                // Updating only thumbnail clicks leaves system Back targeting the
                // originally opened tile while the snapshot shows a different image.
                rememberTransitionImage(position);
                if (vibration != null) vibration.pageSnap();
                updateChromeForPosition(position);
                boolean isVideo = adapter != null && adapter.isVideoPosition(position);
                if (isVideo) {
                    resetScaleText();
                    if (adapter != null) adapter.prepareVideoAt(position);
                } else {
                    if (adapter != null) adapter.stopVideo();
                    updateScaleText();
                }
                updateFileActions();
                if (isCompareMode() && ssivListener != null) ssivListener.onPageSwitched();
                linearRecyclerView.smoothScrollToPosition(position);
                onPageHdrSelected(position);
                viewPager.setUserInputEnabled(true);
                // Re-arm preview preload for the new window so neighbors remain instant.
                if (adapter != null) adapter.preloadPreviews(position);
                updateExif(true);
            }
            @Override public void onPageScrollStateChanged(int state) {
                if (state == ViewPager2.SCROLL_STATE_IDLE && deferredReleasePos != -1) {
                    CustomSSIV prev = adapter != null ? adapter.getActiveSsiv(deferredReleasePos) : null;
                    if (prev == null) prev = getSsivAt(deferredReleasePos);
                    if (adapter != null) adapter.releaseHdrForPosition(prev, deferredReleasePos);
                    deferredReleasePos = -1;
                    updateWindowColorMode();
                }
            }
        };
        viewPager.registerOnPageChangeCallback(pageCallback);
        updateExif();
    }

    @Override public void onResume() {
        super.onResume();
        if (fragmentGalleryImageViewerBinding != null)
            updateMiniExifVisibility();
        if (fragmentGalleryImageViewerBinding != null && viewPager != null) {
            updateChromeForPosition(viewPager.getCurrentItem());
            updateFileActions();
        }
        if (adapter != null && viewPager != null
                && isVideoPosition(viewPager.getCurrentItem())) {
            adapter.prepareVideoAt(viewPager.getCurrentItem());
        }
        if (adapter != null && viewPager != null) {
            int position = viewPager.getCurrentItem();
            seek_position = position;
            if (adapter.isHdrActive(position)) {
                updateWindowColorMode();
                updateHdrToggleUi(adapter.isHdrAvailable(position), true);
            } else {
                CustomSSIV ssiv = getSsivAt(position);
                if (ssiv != null) adapter.loadHdrForPosition(ssiv, position);
                else viewPager.post(() -> adapter.loadHdrForPosition(getSsivAt(position), position));
                updateHdrToggleUi(adapter.isHdrAvailable(position), false);
                updateWindowColorMode();
            }
        }
    }

    @Override public void onPause() {
        super.onPause();
        if (viewPager != null) seek_position = viewPager.getCurrentItem();
        if (adapter != null) adapter.pauseVideo();
        UltraHdrGalleryUtil.setWindowColorMode(
                getActivity(), ActivityInfo.COLOR_MODE_DEFAULT);
        if (adapter != null && viewPager != null) {
            int position = viewPager.getCurrentItem();
            updateHdrToggleUi(adapter.isHdrAvailable(position), false);
        }
        if (viewPager != null) viewPager.setUserInputEnabled(true);
        if (deferredReleasePos != -1 && adapter != null) {
            CustomSSIV prev = adapter.getActiveSsiv(deferredReleasePos);
            if (prev == null) prev = getSsivAt(deferredReleasePos);
            adapter.releaseHdrForPosition(prev, deferredReleasePos);
            deferredReleasePos = -1;
        }
        // C: trim caches when backgrounded to drop baseline quickly on 4GB
    }

    private void onPageHdrSelected(int position) {
        updateFileActions();
        // A decoder/window-mode switch during the shared image morph changes its
        // pixels underneath the snapshot. onResume enables HDR after enter finishes.
        if (adapter == null || !isResumed()) return;
        if (lastHdrPosition >= 0 && lastHdrPosition != position) {
            deferredReleasePos = lastHdrPosition;
        }
        lastHdrPosition = position;
        CustomSSIV cur = adapter.getActiveSsiv(position);
        if (cur == null) cur = getSsivAt(position);
        if (cur != null) adapter.loadHdrForPosition(cur, position);
        else viewPager.post(() -> adapter.loadHdrForPosition(getSsivAt(position), position));
        updateWindowColorMode();
    }

    private void updateWindowColorMode() {
        if (getActivity() == null || adapter == null || viewPager == null || !isResumed()) return;
        int current = viewPager.getCurrentItem();
        boolean needHdr = adapter.isHdrActive(current);
        boolean needWide = adapter.isWideGamut(current);
        if (!isCompareMode() && deferredReleasePos != -1) {
            needHdr |= adapter.isHdrActive(deferredReleasePos);
            needWide |= adapter.isWideGamut(deferredReleasePos);
        }
        if (needHdr) {
            UltraHdrGalleryUtil.setWindowColorMode(
                    getActivity(), ActivityInfo.COLOR_MODE_HDR);
            return;
        }
        UltraHdrGalleryUtil.setWindowColorMode(getActivity(), needWide
                ? ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
                : ActivityInfo.COLOR_MODE_DEFAULT);
    }

    @Override public void onHdrStateChanged(int position, boolean isHdr) {
        if (getActivity() != null && viewPager != null && position == viewPager.getCurrentItem()) {
            updateWindowColorMode();
            updateHdrToggleUi(adapter != null && adapter.isHdrAvailable(position), isHdr);
        }
    }

    @Override public void onP3StateChanged(int position, boolean wideGamut) {
        if (!isResumed()) return;
        if (getActivity() != null && viewPager != null
                && position == viewPager.getCurrentItem()) {
            updateWindowColorMode();
        }
    }

    private void onHdrToggleClicked(View view) {
        if (adapter == null || viewPager == null) return;
        int position = viewPager.getCurrentItem();
        if (!adapter.isHdrAvailable(position)) return;
        if (vibration != null) vibration.toggle(!adapter.isHdrActive(position));
        CustomSSIV ssiv = getSsivAt(position);
        if (adapter.isHdrActive(position)) {
            adapter.releaseHdrForPosition(ssiv, position);
            // An active P3 base may still need WIDE_COLOR_GAMUT after HDR off.
            updateWindowColorMode();
            updateHdrToggleUi(true, false);
        } else {
            adapter.loadHdrForPosition(ssiv, position);
        }
    }

    @Override public void onHdrAvailabilityChanged(int position, boolean isUltraHdr) {
        if (viewPager != null && position == viewPager.getCurrentItem()) {
            boolean isHdr = adapter != null && adapter.isHdrActive(position);
            updateHdrToggleUi(isUltraHdr, isHdr);
        }
    }

    private void updateHdrToggleUi(boolean isUltraHdr, boolean isHdr) {
        if (fragmentGalleryImageViewerBinding == null || fragmentGalleryImageViewerBinding.hdrToggleText == null) return;
        boolean capable = getContext() != null
                && UltraHdrGalleryUtil.isDeviceHdrCapable(getContext());
        if (!isUltraHdr || !capable || !fragmentGalleryImageViewerBinding.getButtonsVisible()) {
            fragmentGalleryImageViewerBinding.hdrToggleText.setVisibility(View.GONE);
            return;
        }
        fragmentGalleryImageViewerBinding.hdrToggleText.setVisibility(View.VISIBLE);
        fragmentGalleryImageViewerBinding.hdrToggleText.setImageResource(isHdr ? R.drawable.ic_ultra_hdr : R.drawable.ic_ultra_hdr_off);
    }

    public void setSsivListener(SSIVListener ssivListener) { this.ssivListener = ssivListener; }
    public CustomSSIV getCurrentSSIV() { return getSsivAt(viewPager != null ? viewPager.getCurrentItem() : seek_position); }

    private CustomSSIV getSsivAt(int position) {
        if (adapter == null || viewPager == null) return null;
        CustomSSIV fromMap = adapter.getActiveSsiv(position);
        if (fromMap != null) return fromMap;
        try {
            RecyclerView rv = (RecyclerView) viewPager.getChildAt(0);
            if (rv != null) {
                RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(position);
                if (vh instanceof ImageAdapter.Holder) return ((ImageAdapter.Holder) vh).getSsiv();
                for (int i = 0; i < rv.getChildCount(); i++) {
                    View child = rv.getChildAt(i);
                    RecyclerView.ViewHolder ch = rv.getChildViewHolder(child);
                    if (ch != null && ch.getBindingAdapterPosition() == position && ch instanceof ImageAdapter.Holder) {
                        return ((ImageAdapter.Holder) ch).getSsiv();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void onBack(View view) {
        if (vibration != null) vibration.confirm();
        leaveViewer();
    }

    private void leaveViewer() {
        // Match system back: pop the nav graph; only finish when launched externally.
        if (navController != null && navController.navigateUp()) return;
        if (getActivity() != null) getActivity().finish();
    }

    private boolean isVideoPosition(int position) {
        return galleryItems != null && position >= 0 && position < galleryItems.size()
                && galleryItems.get(position).isVideo();
    }

    private void onQuickCompare(View view) {
        if (isVideoPosition(viewPager.getCurrentItem())) {
            if (vibration != null) vibration.reject();
            Toast.makeText(getContext(), R.string.gallery_compare_photos_only, Toast.LENGTH_SHORT).show();
            return;
        }
        int otherPosition = comparisonPosition();
        if (otherPosition >= 0) {
            if (vibration != null) vibration.confirm();
            NavController navController = Navigation.findNavController(view);
            Bundle b = new Bundle(2);
            b.putInt(Constants.IMAGE1_KEY, viewPager.getCurrentItem());
            b.putInt(Constants.IMAGE2_KEY, otherPosition);
            navController.navigate(R.id.action_imageViewerFragment_to_imageCompareFragment, b);
        } else {
            if (vibration != null) vibration.reject();
            Toast.makeText(getContext(), R.string.gallery_no_photos_to_compare, Toast.LENGTH_SHORT).show();
        }
    }

    private int comparisonPosition() {
        if (isCurrentArchive() || galleryItems == null || galleryItems.size() < 2) return -1;
        int current = viewPager.getCurrentItem();
        if (isVideoPosition(current)) return -1;
        for (int offset = 1; offset < galleryItems.size(); offset++) {
            int candidate = (current + offset) % galleryItems.size();
            if (!galleryItems.get(candidate).getFile().isBurstArchive() && !isVideoPosition(candidate)) return candidate;
        }
        return -1;
    }

    private boolean isCurrentArchive() {
        int position = viewPager == null ? seek_position : viewPager.getCurrentItem();
        return galleryItems != null && position >= 0 && position < galleryItems.size()
                && galleryItems.get(position).getFile().isBurstArchive();
    }

    private void updateFileActions() {
        if (fragmentGalleryImageViewerBinding == null) return;
        int position = viewPager == null ? seek_position : viewPager.getCurrentItem();
        boolean archive = isCurrentArchive();
        boolean video = isVideoPosition(position);
        boolean mediaActionsHidden = archive || video;
        fragmentGalleryImageViewerBinding.bottomControlsContainer.edit.setVisibility(mediaActionsHidden ? View.INVISIBLE : View.VISIBLE);
        fragmentGalleryImageViewerBinding.bottomControlsContainer.exif.setVisibility(mediaActionsHidden ? View.INVISIBLE : View.VISIBLE);
        fragmentGalleryImageViewerBinding.topControlsContainer.galleryQuickCompareButton
                .setVisibility(video || comparisonPosition() < 0 ? View.INVISIBLE : View.VISIBLE);
        if (video) {
            fragmentGalleryImageViewerBinding.setMiniExifVisible(false);
            isExifVisible = false;
            fragmentGalleryImageViewerBinding.setExifDialogVisible(false);
            resetScaleText();
            clearExifBlur();
        } else {
            updateMiniExifVisibility();
        }
    }

    private void updateMiniExifVisibility() {
        if (fragmentGalleryImageViewerBinding == null) return;
        boolean hasImage = !isCurrentArchive() || getCurrentSSIV() != null;
        fragmentGalleryImageViewerBinding.setMiniExifVisible(hasImage && !fragmentGalleryImageViewerBinding.getButtonsVisible());
        if (!hasImage) resetScaleText();
    }

    private void rememberTransitionImage(int position) {
        if (!isCompareMode() && galleryItems != null && position >= 0 && position < galleryItems.size()) {
            viewModel.setTransitionImageId(galleryItems.get(position).getFile().getId());
        }
    }

    private void onGalleryButtonClick(View view) {
        if (vibration != null) vibration.confirm();
        rememberTransitionImage(viewPager.getCurrentItem());
        Long id = viewModel.getTransitionImageId();
        androidx.navigation.fragment.FragmentNavigator.Extras extras = id == null ? null
                : new androidx.navigation.fragment.FragmentNavigator.Extras.Builder()
                .addSharedElement(viewPager, com.particlesdevs.photoncamera.gallery.helper.GalleryTransitions.tileName(id)).build();
        com.particlesdevs.photoncamera.gallery.helper.GalleryNavigation.showLibrary(navController, extras);
    }

    @Nullable
    static ImageFile fileAt(List<GalleryItem> items, int position, @Nullable Uri expectedUri) {
        if (items == null || position < 0 || position >= items.size()) return null;
        if (!(items.get(position).getFile() instanceof ImageFile file)) return null;
        Uri uri = file.getFileUri();
        if (uri == null || (expectedUri != null && !expectedUri.equals(uri))) return null;
        return file;
    }

    @Nullable
    private ImageFile currentFile(@Nullable Uri expectedUri) {
        if (!isAdded() || getView() == null || viewPager == null) return null;
        return fileAt(galleryItems, viewPager.getCurrentItem(), expectedUri);
    }

    private void onEditButtonClick(View view) {
        ImageFile file = currentFile(null);
        if (file == null || file.isBurstArchive()) return;
        if (vibration != null) vibration.confirm();
        if (file.isVideo()) {
            Toast.makeText(getContext(), R.string.gallery_video_edit_unsupported, Toast.LENGTH_SHORT).show();
            return;
        }
        String fileName = file.getDisplayName();
        String mediaType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(FileUtils.getExtension(fileName));
        Uri uri = file.getFileUri();
        Intent editIntent = new Intent(Intent.ACTION_EDIT);
        editIntent.setDataAndType(uri, mediaType);
        String outPutFileUri = uri.toString().replace(fileName, ImagePath.generateNewFileName("IMG") + '.' + FileUtils.getExtension(fileName));
        editIntent.putExtra(MediaStore.EXTRA_OUTPUT, outPutFileUri);
        editIntent.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(editIntent, null);
        startActivityForResult(chooser, Constants.REQUEST_EDIT_IMAGE);
    }

    @Override public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == Constants.REQUEST_EDIT_IMAGE) {
            if (resultCode == Activity.RESULT_OK) exifDialogViewModel.invalidateAfterEdit();
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                if (vibration != null) vibration.confirm();
                String savedFilePath = data.getData().getPath();
                Toast.makeText(getContext(), getString(R.string.gallery_edit_saved, savedFilePath), Toast.LENGTH_LONG).show();
                // Re-enumerate in the background, then rebuild the adapter with
                // the fresh list on the main thread.
                viewModel.fetchAllMedia(() -> {
                    initImageAdapter(viewModel.getCurrentFolderImages().getValue());
                    refreshLinearGridAdapter(viewModel.getCurrentFolderImages().getValue());
                    updateExif();
                });
            }
        }
    }

    private void refreshLinearGridAdapter(List<GalleryItem> galleryItems) {
        linearGridAdapter.setGalleryItemList(galleryItems);
        linearGridAdapter.notifyDataSetChanged();
    }

    private void onDeleteButtonClick(View view) {
        ImageFile target = currentFile(null);
        if (target == null || pendingDeleteUri != null) return;
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(requireContext());
        builder.setMessage(R.string.sure_delete).setTitle(android.R.string.dialog_alert_title).setIcon(R.drawable.ic_delete).setNegativeButton(R.string.cancel, (dialog, which) -> dialog.dismiss())
                .setPositiveButton(R.string.yes, (dialog, which) -> {
                    // The folder can refresh or become empty while the dialog is open.
                    ImageFile file = currentFile(target.getFileUri());
                    if (file == null || pendingDeleteUri != null) return;
                    if (vibration != null) vibration.confirm();
                    pendingDeleteUri = file.getFileUri().toString();
                    GalleryFileOperations.deleteImageFiles(getActivity(), Collections.singletonList(file), this::handleImagesDeletedCallback);
                });
        BlurSupport.show(builder.create());
    }

    private void onShareButtonClick(View view) {
        ImageFile file = currentFile(null);
        if (file == null) return;
        if (vibration != null) vibration.confirm();
        Intent intent = GalleryShare.createIntent(Collections.singletonList(file));
        startActivity(Intent.createChooser(intent, null));
    }

    private void onExifButtonClick(View view) {
        isExifVisible = !isExifVisible;
        if (vibration != null) vibration.toggle(isExifVisible);
        fragmentGalleryImageViewerBinding.setExifDialogVisible(isExifVisible);
        updateExif();
    }

    private void onDescriptionToggleClicked(View view) {
        if (fragmentGalleryImageViewerBinding == null || fragmentGalleryImageViewerBinding.exifLayout == null) return;
        View panel = fragmentGalleryImageViewerBinding.exifLayout.getRoot();
        Context context = view.getContext();
        isDescriptionExpanded = !isDescriptionExpanded;
        if (vibration != null) vibration.toggle(isDescriptionExpanded);
        int duration = Motion.durationMedium1(context);
        TimeInterpolator interpolator = Motion.emphasized(context);
        // Animate the panel's bounds so the description is revealed downwards;
        // ChangeBounds interpolates the panel and every child below the toggle.
        ViewGroup parent = panel.getParent() instanceof ViewGroup ? (ViewGroup) panel.getParent() : null;
        TransitionManager.beginDelayedTransition(parent != null ? parent : (ViewGroup) panel,
                new ChangeBounds().setDuration(duration).setInterpolator(interpolator));
        fragmentGalleryImageViewerBinding.exifLayout.setDescriptionExpanded(isDescriptionExpanded);
        fragmentGalleryImageViewerBinding.exifLayout.executePendingBindings();
        if (!isCurrentArchive()) startDescriptionBlurClock(panel, duration, interpolator);
        updateDescriptionToggleUi();
    }

    /**
     * The backdrop is a snapshot of the image behind the panel, so it has to be
     * recaptured at the panel's current, animated size every frame -- otherwise
     * the stale capture only stretches over the new area and the blur visibly
     * lands after the text. A clock with the transition's duration/interpolator
     * keeps the captures aligned with the bounds animation, then posts one last
     * capture a frame after the panel settles.
     */
    private void startDescriptionBlurClock(View panel, int duration, TimeInterpolator interpolator) {
        if (descriptionBlurClock != null) {
            descriptionBlurClock.cancel();
        }
        ValueAnimator clock = ValueAnimator.ofFloat(0f, 1f).setDuration(duration);
        clock.setInterpolator(interpolator);
        clock.addUpdateListener(animation -> showExifBackdrop());
        clock.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                boolean finished = descriptionBlurClock == clock;
                if (finished) descriptionBlurClock = null;
                if (finished && getView() != null) {
                    panel.post(ImageViewerFragment.this::showExifBackdrop);
                }
            }
        });
        descriptionBlurClock = clock;
        clock.start();
    }

    private void updateDescriptionToggleUi() {
        if (fragmentGalleryImageViewerBinding == null || fragmentGalleryImageViewerBinding.exifLayout == null) return;
        ImageView toggle = fragmentGalleryImageViewerBinding.exifLayout.exifDescriptionToggle;
        if (toggle == null) return;
        Context context = toggle.getContext();
        toggle.animate()
                .rotation(isDescriptionExpanded ? 0f : 180f)
                .setDuration(Motion.durationShort4(context))
                .setInterpolator(Motion.emphasized(context))
                .start();
        toggle.setContentDescription(context.getString(isDescriptionExpanded
                ? R.string.exif_hide_description : R.string.exif_show_description));
    }

    static int edgeTapTarget(int position, int count, float x, boolean rtl) {
        int step = x < 0.2f ? -1 : x > 0.8f ? 1 : 0;
        int target = position + (rtl ? -step : step);
        return target >= 0 && target < count ? target : position;
    }

    private void onImageViewClicked(int position, float tapFraction) {
        if (getView() == null || position != viewPager.getCurrentItem()) return;
        if (vibration != null) vibration.chromeToggle();
        if (isCompareMode()) {
            onExifButtonClick(null);
            fragmentGalleryImageViewerBinding.setMiniExifVisible(!isExifVisible);
        } else {
            if (viewPager.isUserInputEnabled() && PreferenceKeys.galleryEdgeTapsEnabled()) {
                int target = edgeTapTarget(position, adapter.getItemCount(), tapFraction,
                        viewPager.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL);
                if (target != position) {
                    viewPager.setCurrentItem(target, true);
                    return;
                }
            }
            fragmentGalleryImageViewerBinding.setButtonsVisible(!fragmentGalleryImageViewerBinding.getButtonsVisible());
            galleryChromeVisible = fragmentGalleryImageViewerBinding.getButtonsVisible();
            updateHdrToggleUi(adapter != null && adapter.isHdrAvailable(position), adapter != null && adapter.isHdrActive(position));
            updateMiniExifVisibility();
            if (isExifVisible) {
                fragmentGalleryImageViewerBinding.setExifDialogVisible(fragmentGalleryImageViewerBinding.getButtonsVisible());
                updateExif();
            }
        }
    }

    /**
     * Gallery chrome follows the last state the user left it in, on photo and
     * video pages alike. Video pages additionally shift the player controller
     * above the bottom controls while chrome is shown.
     */
    private void updateChromeForPosition(int position) {
        if (fragmentGalleryImageViewerBinding == null) return;
        fragmentGalleryImageViewerBinding.setButtonsVisible(galleryChromeVisible);
        updateMiniExifVisibility();
        if (isVideoPosition(position)) {
            resetScaleText();
            updateHdrToggleUi(false, false);
            if (viewPager != null) viewPager.post(this::updateVideoControllerInsets);
        }
    }

    /**
     * Follows video playback: while playing, gallery chrome hides and the
     * controller drops back to the bottom edge; on pause/end the chrome
     * returns. The stored photo chrome state is left untouched so swiping
     * back and forth never loses it. The controller's own tap show/hide is
     * untouched.
     */
    private void onVideoPlayingChanged(int position, boolean playing) {
        if (!isAdded() || fragmentGalleryImageViewerBinding == null || viewPager == null) return;
        if (position != viewPager.getCurrentItem() || !isVideoPosition(position)) return;
        if (playing) {
            isExifVisible = false;
            fragmentGalleryImageViewerBinding.setExifDialogVisible(false);
            fragmentGalleryImageViewerBinding.setButtonsVisible(false);
            fragmentGalleryImageViewerBinding.setMiniExifVisible(false);
            resetScaleText();
            updateHdrToggleUi(false, false);
            updateVideoControllerInsets();
        } else {
            updateChromeForPosition(position);
        }
    }

    /**
     * Moves the player controller above the gallery bottom controls while
     * chrome is shown; back to the bottom edge once chrome is hidden.
     */
    private void updateVideoControllerInsets() {
        if (adapter == null || viewPager == null || fragmentGalleryImageViewerBinding == null) return;
        int position = viewPager.getCurrentItem();
        if (!adapter.isVideoPosition(position)) return;
        int bottomInset = 0;
        if (fragmentGalleryImageViewerBinding.getButtonsVisible()
                && fragmentGalleryImageViewerBinding.bottomControlsContainer != null) {
            View bottomControls = fragmentGalleryImageViewerBinding.bottomControlsContainer.getRoot();
            if (bottomControls != null) bottomInset = Math.max(0, bottomControls.getHeight());
        }
        adapter.setVideoControllerBottomInset(position, bottomInset);
    }

    private void onEmptyViewClicked(View view) {
        NavController navController = Navigation.findNavController(view);
        navController.navigate(R.id.action_imageViewerFragment_to_gallerySettingsFragment);
    }

    public void updateScaleText() {
        SubsamplingScaleImageView view = getCurrentSSIV();
        if (view != null && fragmentGalleryImageViewerBinding != null) {
            float minScale = view.getMinScale();
            // Compare panes and small embedded previews use fit-to-screen as 100%.
            float zoom = (isCompareMode() || isCurrentArchive()) && view.isReady() && minScale > 0f
                    ? view.getScale() / minScale : view.getScale();
            updateScaleText(zoom);
        }
    }

    void updateScaleText(float zoom) {
        if (fragmentGalleryImageViewerBinding != null) {
            fragmentGalleryImageViewerBinding.setScale(String.format(Locale.ROOT, "%.0f%%", (zoom * 100)));
        }
    }

    public void resetScaleText() { if (fragmentGalleryImageViewerBinding!=null) fragmentGalleryImageViewerBinding.setScale(""); }

    private void updateExif() {
        updateExif(false);
    }

    private void updateExif(boolean pageChanged) {
        if (!isAdded() || viewPager == null) return;
        if (pageChanged) exifDialogViewModel.invalidatePendingHistogram();
        updateFileActions();
        viewPager.removeCallbacks(histogramUpdate);
        int position = viewPager.getCurrentItem();
        if (galleryItems != null && !galleryItems.isEmpty() && position < galleryItems.size()) {
            GalleryItem galleryItem = galleryItems.get(position);
            if (captionItem != galleryItem) {
                captionItem = galleryItem;
                exifDialogViewModel.showSelection(galleryItem.getFile());
            }
            boolean archive = galleryItem.getFile().isBurstArchive();
            boolean detailsVisible = Boolean.TRUE.equals(fragmentGalleryImageViewerBinding.getExifDialogVisible());
            if (galleryItem.isVideo()) {
                exifDialogViewModel.updateVideoModel(galleryItem, this::updateDescriptionToggleUi);
                exifDialogViewModel.invalidatePendingHistogram();
            } else if (archive && !detailsVisible) {
                // An older ZIP can require streaming past its first RAW strip. Do not do
                // that for a swipe or preview unless the details panel is actually open.
                exifDialogViewModel.cancelPendingMetadata();
            } else {
                CustomSSIV page = archive ? null : getCurrentSSIV();
                android.graphics.Point dimensions = page != null && page.isReady()
                        ? new android.graphics.Point(page.getSWidth(), page.getSHeight()) : null;
                exifDialogViewModel.updateModel(requireContext().getContentResolver(), galleryItem,
                        dimensions, this::updateDescriptionToggleUi);
                if (!archive) {
                    exifDialogViewModel.preloadNeighbors(position > 0 ? galleryItems.get(position - 1) : null,
                            position + 1 < galleryItems.size() ? galleryItems.get(position + 1) : null);
                }
                if (detailsVisible && !galleryItem.getFile().isZip()) {
                    if (pageChanged) viewPager.postDelayed(histogramUpdate, 120);
                    else histogramUpdate.run();
                }
            }
        }
        syncExifBlur();
    }

    /**
     * Shows, refits or clears the frosted-glass backdrop behind the EXIF
     * panel. The current page's preview bitmap is shown blurred (GPU
     * RenderEffect), clipped to the panel's rounded corners.
     */
    private void syncExifBlur() {
        if (!isAdded() || fragmentGalleryImageViewerBinding == null) {
            return;
        }
        boolean panelVisible = Boolean.TRUE.equals(fragmentGalleryImageViewerBinding.getExifDialogVisible());
        if (!panelVisible || isCurrentArchive() || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            // Archives have no photo preview; below API 33 there is no mask-after-blur.
            clearExifBlur();
            return;
        }
        // Show the scrim right away: the first blurred frame lands a few ms later
        // and the opaque panel must not flash in between.
        if (fragmentGalleryImageViewerBinding.exifLayout != null) {
            ExifBackdropView backdrop = fragmentGalleryImageViewerBinding.exifLayout.exifBlurBackdrop;
            if (backdrop == null || backdrop.getVisibility() != View.VISIBLE) {
                View panel = fragmentGalleryImageViewerBinding.exifLayout.getRoot();
                if (panel != null) {
                    panel.setBackgroundResource(R.drawable.exif_background_scrim);
                }
            }
        }
        scheduleExifBlurShow();
    }

    /** Shows the backdrop as soon as possible: panel opened, page changed or panel resized. */
    private void scheduleExifBlurShow() {
        if (!isAdded() || fragmentGalleryImageViewerBinding == null) {
            return;
        }
        if (isCurrentArchive() || !Boolean.TRUE.equals(fragmentGalleryImageViewerBinding.getExifDialogVisible())) {
            return;
        }
        exifBlurRetries = 0;
        exifBlurHandler.removeCallbacks(exifBlurShowRunnable);
        exifBlurHandler.post(exifBlurShowRunnable);
    }

    /**
     * Puts the current page's preview bitmap behind the panel as frosted
     * glass. The small preview the gallery already keeps cached is blurred
     * entirely on the GPU (RenderEffect) — there is no view capture, nothing
     * tracks pan/zoom, and the bitmap is simply reused for the whole page.
     */
    private void showExifBackdrop() {
        if (!isAdded() || fragmentGalleryImageViewerBinding == null) {
            return;
        }
        if (isCurrentArchive() || !Boolean.TRUE.equals(fragmentGalleryImageViewerBinding.getExifDialogVisible())) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        View panel = fragmentGalleryImageViewerBinding.exifLayout.getRoot();
        ExifBackdropView backdrop = fragmentGalleryImageViewerBinding.exifLayout.exifBlurBackdrop;
        if (panel == null || backdrop == null) {
            return;
        }
        Bitmap preview = adapter != null && viewPager != null
                ? adapter.getPreviewBitmap(viewPager.getCurrentItem()) : null;
        if (panel.getWidth() <= 0 || panel.getHeight() <= 0
                || preview == null || preview.isRecycled()) {
            if (exifBlurRetries++ < EXIF_BLUR_MAX_RETRIES) {
                exifBlurHandler.removeCallbacks(exifBlurShowRunnable);
                exifBlurHandler.postDelayed(exifBlurShowRunnable, EXIF_BLUR_RETRY_MS);
            }
            return;
        }
        exifBlurRetries = 0;
        if (!prepareExifBackdropEffect(panel.getWidth(), panel.getHeight())) {
            return;
        }
        panel.getLocationOnScreen(exifPanelLocation);
        setupExifBackdropTracking(preview, panel);
        exifWorkMatrix.set(exifBaseMatrix);
        // Apply the effect before showing the bitmap so the first visible frame
        // is already blurred (no sharp flash).
        backdrop.setRenderEffect(exifBackdropEffect);
        backdrop.setBackdropBitmap(preview);
        backdrop.setBackdropMatrix(exifBaseMatrix);
        backdrop.setVisibility(View.VISIBLE);
        if (!exifBackdropShown) {
            // Keep a rounded (transparent) background so the panel outline stays round.
            panel.setBackgroundResource(R.drawable.exif_background_transparent);
            exifBackdropShown = true;
        }
    }

    /**
     * Places the backdrop so its content matches the image currently behind
     * the panel EXACTLY: the base matrix is solved from the SSIV's live
     * coordinate mapping (orientation, zoom and pan included) at 1:1 scale —
     * no crop, no shrink, nothing offset. Areas of the panel beyond the image
     * fill from the bitmap's clamped edges (the letterbox bands they cover).
     * Falls back to a plain center-crop when the SSIV cannot map yet. Always
     * re-anchors gesture tracking afterwards.
     */
    private void setupExifBackdropTracking(Bitmap preview, View panel) {
        int panelW = panel.getWidth();
        int panelH = panel.getHeight();
        exifBackdropBmpW = preview.getWidth();
        exifBackdropBmpH = preview.getHeight();
        exifPanelW = panelW;
        exifPanelH = panelH;
        exifTrackPivot.set(panelW * 0.5f, panelH * 0.5f);
        panel.getLocationOnScreen(exifPanelLocation);
        CustomSSIV ssiv = getCurrentSSIV();
        boolean mapped = false;
        if (ssiv != null && ssiv.isReady() && ssiv.getSWidth() > 0 && ssiv.getSHeight() > 0
                && viewPager != null) {
            // Page origin from the ViewPager, never from the SSIV: during a
            // swipe the page (SSIV included) is transiently translated inside
            // the pager, so the SSIV's own screen location would bake the
            // swipe offset into the solved mapping. The pager itself is fixed.
            viewPager.getLocationOnScreen(exifSsivLocation);
            mapped = buildMappedBaseMatrix(ssiv,
                    exifPanelLocation[0] - exifSsivLocation[0],
                    exifPanelLocation[1] - exifSsivLocation[1]);
        }
        if (!mapped) {
            float cover = Math.max(panelW / exifBackdropBmpW, panelH / exifBackdropBmpH);
            exifBaseMatrix.reset();
            exifBaseMatrix.postScale(cover, cover);
            exifBaseMatrix.postTranslate((panelW - exifBackdropBmpW * cover) * 0.5f,
                    (panelH - exifBackdropBmpH * cover) * 0.5f);
        }
        anchorExifBackdropTracking();
    }

    /**
     * Solves the preview-bitmap → panel-local affine from three corner
     * correspondences of the SSIV's live mapping. The upright image corners
     * are identified numerically from the mapped source corners (the mapping
     * only rotates in 90° steps), so every EXIF orientation is handled.
     */
    private boolean buildMappedBaseMatrix(CustomSSIV ssiv, float panelOffX, float panelOffY) {
        float srcW = ssiv.getSWidth();
        float srcH = ssiv.getSHeight();
        PointF v00 = ssiv.sourceToViewCoord(0, 0);
        PointF v10 = ssiv.sourceToViewCoord(srcW, 0);
        PointF v01 = ssiv.sourceToViewCoord(0, srcH);
        PointF v11 = ssiv.sourceToViewCoord(srcW, srcH);
        if (v00 == null || v10 == null || v01 == null || v11 == null) {
            return false;
        }
        // Upright corners by their extremes in view space.
        PointF tl = extremalCorner(v00, v10, v01, v11, 1f, 1f);   // min x+y
        PointF tr = extremalCorner(v00, v10, v01, v11, -1f, 1f);  // min y-x
        PointF bl = extremalCorner(v00, v10, v01, v11, 1f, -1f);  // min x-y
        if (tl == tr || tl == bl || tr == bl) {
            return false;
        }
        // Preview corners (0,0), (bmpW,0), (0,bmpH) -> panel-local positions.
        float qtlX = tl.x - panelOffX, qtlY = tl.y - panelOffY;
        float f1X = (tr.x - panelOffX) - qtlX, f1Y = (tr.y - panelOffY) - qtlY;
        float f2X = (bl.x - panelOffX) - qtlX, f2Y = (bl.y - panelOffY) - qtlY;
        if (exifBackdropBmpW <= 0f || exifBackdropBmpH <= 0f) {
            return false;
        }
        exifBaseMatrix.setValues(new float[]{
                f1X / exifBackdropBmpW, f2X / exifBackdropBmpH, qtlX,
                f1Y / exifBackdropBmpW, f2Y / exifBackdropBmpH, qtlY,
                0f, 0f, 1f});
        return true;
    }

    /** The corner minimizing {@code sx*x + sy*y}. */
    private static PointF extremalCorner(PointF a, PointF b, PointF c, PointF d, float sx, float sy) {
        PointF best = a;
        float bestKey = a.x * sx + a.y * sy;
        for (PointF p : new PointF[]{b, c, d}) {
            float key = p.x * sx + p.y * sy;
            if (key < bestKey) {
                best = p;
                bestKey = key;
            }
        }
        return best;
    }

    /**
     * Records the content anchor the tracking follows: the source coordinate
     * currently at the panel's centre. Returns true when tracking is live
     * (a ready SSIV could map the coordinates).
     */
    private boolean anchorExifBackdropTracking() {
        exifTrackSsiv = null;
        if (fragmentGalleryImageViewerBinding == null || exifPanelW <= 0) {
            return false;
        }
        View panel = fragmentGalleryImageViewerBinding.exifLayout.getRoot();
        CustomSSIV ssiv = getCurrentSSIV();
        if (panel == null || ssiv == null || !ssiv.isReady() || viewPager == null) {
            return false;
        }
        panel.getLocationOnScreen(exifPanelLocation);
        // Pager origin, not the SSIV's (see setupExifBackdropTracking): stable
        // even while the page is mid-swipe.
        viewPager.getLocationOnScreen(exifSsivLocation);
        float cx = exifPanelLocation[0] + exifPanelW * 0.5f - exifSsivLocation[0];
        float cy = exifPanelLocation[1] + exifPanelH * 0.5f - exifSsivLocation[1];
        PointF src = ssiv.viewToSourceCoord(cx, cy);
        if (src == null) {
            return false;
        }
        exifTrackSsiv = ssiv;
        exifTrackAnchorSrc.set(src.x, src.y);
        exifTrackAnchorView.set(cx, cy);
        exifTrackBaseScale = ssiv.getScale() > 0f ? ssiv.getScale() : 1f;
        return true;
    }

    /**
     * Moves the frozen backdrop with the gesture: the already-blurred preview
     * bitmap is transformed, never recaptured — under the 32dp blur this is
     * indistinguishable from blurring the live view. Pan slides the bitmap
     * along the SSIV's live coordinate mapping; zoom scales it by the same
     * ratio around the anchor. Pans that run past the bitmap's bounds fill
     * from its clamped edges (invisible under the blur) until the settle
     * re-anchor re-centres the true mapping.
     */
    private void updateExifBackdropTransform() {
        if (exifTrackSsiv == null || fragmentGalleryImageViewerBinding == null
                || exifBackdropBmpW <= 0f) {
            return;
        }
        if (!Boolean.TRUE.equals(fragmentGalleryImageViewerBinding.getExifDialogVisible())) {
            return;
        }
        ExifBackdropView backdrop = fragmentGalleryImageViewerBinding.exifLayout.exifBlurBackdrop;
        if (backdrop == null || backdrop.getVisibility() != View.VISIBLE || !exifTrackSsiv.isReady()) {
            return;
        }
        PointF now = exifTrackSsiv.sourceToViewCoord(exifTrackAnchorSrc.x, exifTrackAnchorSrc.y);
        if (now == null) {
            return;
        }
        // The zoom ratio is tracked unclamped: the SSIV's own scale bounds
        // (minScale..2 absolute) are the only zoom limits, and clamping here
        // would descale the backdrop while the pan delta keeps tracking —
        // visible as drift at deep zoom on high-megapixel images.
        float ratio = exifTrackSsiv.getScale() / exifTrackBaseScale;
        if (!(ratio > 0f) || !Float.isFinite(ratio)) {
            return;
        }
        float dx = now.x - exifTrackAnchorView.x;
        float dy = now.y - exifTrackAnchorView.y;
        exifWorkMatrix.set(exifBaseMatrix);
        exifWorkMatrix.postScale(ratio, ratio, exifTrackPivot.x, exifTrackPivot.y);
        exifWorkMatrix.postTranslate(dx, dy);
        backdrop.setBackdropMatrix(exifWorkMatrix);
        exifBlurHandler.removeCallbacks(exifBlurSettleRunnable);
        exifBlurHandler.postDelayed(exifBlurSettleRunnable, EXIF_BLUR_REANCHOR_MS);
    }

    /**
     * Settle, {@link #EXIF_BLUR_REANCHOR_MS} after the last gesture event:
     * bakes the tracked transform into the base (so nothing pops) and resets
     * the anchor to the current framing.
     */
    private void reanchorExifBackdrop() {
        if (fragmentGalleryImageViewerBinding == null
                || !Boolean.TRUE.equals(fragmentGalleryImageViewerBinding.getExifDialogVisible())) {
            return;
        }
        ExifBackdropView backdrop = fragmentGalleryImageViewerBinding.exifLayout.exifBlurBackdrop;
        if (backdrop == null || backdrop.getVisibility() != View.VISIBLE || exifBackdropBmpW <= 0f) {
            return;
        }
        exifBaseMatrix.set(exifWorkMatrix);
        anchorExifBackdropTracking();
    }

    /**
     * Builds (or refreshes) the GPU effect that blurs the backdrop and then masks
     * it to the panel's rounded rectangle. Returns false when unavailable.
     */
    private boolean prepareExifBackdropEffect(int width, int height) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || width <= 0 || height <= 0) {
            return false;
        }
        if (exifMaskShader == null) {
            exifMaskShader = new RuntimeShader(EXIF_MASK_AGSL);
        }
        if (exifBackdropEffect == null || exifEffectWidth != width || exifEffectHeight != height) {
            exifMaskShader.setFloatUniform("size", width, height);
            exifMaskShader.setFloatUniform("radius",
                    getResources().getDimension(R.dimen.cam_panel_corner_radius));
            exifMaskShader.setFloatUniform("scrim",
                    ((EXIF_BLUR_SCRIM >> 16) & 0xFF) / 255f,
                    ((EXIF_BLUR_SCRIM >> 8) & 0xFF) / 255f,
                    (EXIF_BLUR_SCRIM & 0xFF) / 255f,
                    ((EXIF_BLUR_SCRIM >>> 24) & 0xFF) / 255f);
            float blurRadius = BlurSupport.dpToPx(requireContext(), EXIF_BLUR_RADIUS_DP);
            RenderEffect mask = RenderEffect.createRuntimeShaderEffect(exifMaskShader, "content");
            RenderEffect blur = RenderEffect.createBlurEffect(blurRadius, blurRadius, Shader.TileMode.CLAMP);
            exifBackdropEffect = RenderEffect.createChainEffect(mask, blur);
            exifEffectWidth = width;
            exifEffectHeight = height;
        }
        return true;
    }

    private void clearExifBlur() {
        exifBlurHandler.removeCallbacks(exifBlurShowRunnable);
        exifBlurHandler.removeCallbacks(exifBlurSettleRunnable);
        exifTrackSsiv = null;
        exifBackdropBmpW = 0f;
        exifBackdropBmpH = 0f;
        if (fragmentGalleryImageViewerBinding != null && fragmentGalleryImageViewerBinding.exifLayout != null) {
            ExifBackdropView backdrop = fragmentGalleryImageViewerBinding.exifLayout.exifBlurBackdrop;
            if (backdrop != null) {
                backdrop.setVisibility(View.GONE);
                backdrop.setBackdropBitmap(null);
                BlurSupport.clearBlur(backdrop);
            }
            View panel = fragmentGalleryImageViewerBinding.exifLayout.getRoot();
            if (panel != null) {
                panel.setBackgroundResource(R.drawable.exif_background);
            }
        }
        exifBackdropShown = false;
    }

    private boolean isCompareMode() { return mode != null && mode.equalsIgnoreCase(Constants.COMPARE); }

    void showDeleteFeedback(String message) {
        TextView bubble = deleteFeedback;
        if (bubble == null) return;
        Context context = bubble.getContext();
        deleteFeedbackHandler.removeCallbacks(hideDeleteFeedback);
        bubble.animate().cancel();
        if (bubble.getVisibility() != View.VISIBLE) bubble.setAlpha(0f);
        bubble.setVisibility(View.VISIBLE);
        bubble.setText(message);
        bubble.animate().alpha(1f).setDuration(Motion.durationShort3(context))
                .setInterpolator(Motion.emphasized(context)).start();
        deleteFeedbackHandler.postDelayed(hideDeleteFeedback, DeleteFeedback.durationMillis(context));
    }

    public void handleImagesDeletedCallback(boolean isDeleted) {
        if (deleteFeedback == null || pendingDeleteUri == null) return;
        String deletedUri = pendingDeleteUri;
        pendingDeleteUri = null;
        if (!isDeleted) {
            if (vibration != null) vibration.reject();
            showDeleteFeedback(getString(R.string.gallery_delete_failed));
            return;
        }
        if (vibration != null) vibration.confirm();
        // A refresh while MediaStore asks for confirmation may reorder the folder.
        for (int i = 0; i < galleryItems.size(); i++) {
            if (deletedUri.equals(galleryItems.get(i).getFile().getFileUri().toString())) {
                galleryItems.remove(i);
                seek_position = i;
                break;
            }
        }
        String message = getString(R.string.image_deleted);
        if (galleryItems.isEmpty()) {
            viewModel.setUpdatePending(true);
            androidx.navigation.NavBackStackEntry previous = navController.getPreviousBackStackEntry();
            if (previous != null && previous.getDestination().getId() == R.id.imageLibraryFragment) {
                Bundle result = new Bundle();
                result.putString(DeleteFeedback.MESSAGE, message);
                getParentFragmentManager().setFragmentResult(DeleteFeedback.RESULT_KEY, result);
            }
            leaveViewer();
            return;
        }
        initImageAdapter(galleryItems);
        updateExif();
        showDeleteFeedback(message);
    }
}
