package com.particlesdevs.photoncamera.gallery.adapters;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewbinding.ViewBinding;

import com.google.android.material.card.MaterialCardView;
import com.google.android.material.color.MaterialColors;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.circularbarlib.util.Motion;
import com.particlesdevs.photoncamera.control.Vibration;
import com.particlesdevs.photoncamera.databinding.ThumbnailSquareImageViewBinding;
import com.particlesdevs.photoncamera.gallery.helper.Constants;
import com.particlesdevs.photoncamera.gallery.interfaces.GalleryItemClickedListener;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.model.SelectionHelper;
import com.particlesdevs.photoncamera.util.Utilities;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.WeakHashMap;

/**
 * Created by Vibhor Srivastava on 03-Dec-2020
 */
public class ImageGridAdapter extends RecyclerView.Adapter<ImageGridAdapter.GridItemViewHolder> {

    private static final int RESTING_RADIUS = Utilities.dpToPx(12);
    private static final int ANIMATE_RADIUS = Utilities.dpToPx(20);
    private static final int SELECTION_STROKE_WIDTH = Utilities.dpToPx(2);
    private static final float SELECTION_SCALE_DOWN_FACTOR = 0.8f;
    /**
     * Payload for {@link #notifyItemChanged(int, Object)} when only the
     * selection state changed: the payload rebind touches the selection circle
     * and skips the DataBinding pass, so no thumbnail is requested again.
     */
    private static final String PAYLOAD_SELECTION = "gallery_selection";
    private final ArrayList<View> selectedViews = new ArrayList<>();
    private final SelectionHelper<GalleryItem> selectionHelper = new SelectionHelper<>();
    private final int itemType;
    private List<GalleryItem> galleryItemList;
    private GridAdapterCallback gridAdapterCallback;
    private boolean denseGrid;
    private boolean firstMonthInToolbar;
    private static final int DATE_HEADER_TYPE = Integer.MIN_VALUE;
    // Headers encode the following gallery index as -(index + 1).
    private final ArrayList<Integer> denseRows = new ArrayList<>();
    private final ArrayList<Integer> galleryPositions = new ArrayList<>();
    private final HashMap<Long, Long> headerIds = new HashMap<>();
    private long nextHeaderId = -2;

    private void rebuildDenseRows() {
        denseRows.clear();
        galleryPositions.clear();
        if (!denseGrid || galleryItemList == null) return;
        HashSet<Long> imageIds = new HashSet<>();
        for (GalleryItem item : galleryItemList) imageIds.add(item.getFile().getId());
        long previousMonth = Long.MIN_VALUE;
        for (int i = 0; i < galleryItemList.size(); i++) {
            long month = monthKey(galleryItemList.get(i).getFile().getLastModified());
            if ((i == 0 && !firstMonthInToolbar) || (i > 0 && month != previousMonth)) {
                denseRows.add(-i - 1);
                long imageId = galleryItemList.get(i).getFile().getId();
                Long headerId = headerIds.get(imageId);
                if (headerId == null || imageIds.contains(headerId)) {
                    while (imageIds.contains(nextHeaderId)) nextHeaderId--;
                    headerIds.put(imageId, nextHeaderId--);
                }
            }
            galleryPositions.add(denseRows.size());
            denseRows.add(i);
            previousMonth = month;
        }
    }

    private static long monthKey(long time) {
        Calendar date = Calendar.getInstance();
        date.setTimeInMillis(time);
        return date.get(Calendar.YEAR) * 12L + date.get(Calendar.MONTH);
    }

    public boolean isDateHeader(int adapterPosition) {
        return denseGrid && adapterPosition >= 0 && adapterPosition < denseRows.size()
                && denseRows.get(adapterPosition) < 0;
    }

    /** Returns NO_POSITION for date headers and out-of-range positions. */
    public int getGalleryPosition(int adapterPosition) {
        if (adapterPosition < 0 || adapterPosition >= getItemCount()) return RecyclerView.NO_POSITION;
        return denseGrid ? Math.max(RecyclerView.NO_POSITION, denseRows.get(adapterPosition)) : adapterPosition;
    }

    public int getAdapterPositionForGallery(int galleryPosition) {
        if (galleryItemList == null || galleryPosition < 0 || galleryPosition >= galleryItemList.size()) {
            return RecyclerView.NO_POSITION;
        }
        return denseGrid ? galleryPositions.get(galleryPosition) : galleryPosition;
    }

    public void setFirstMonthInToolbar(boolean enabled) {
        if (firstMonthInToolbar == enabled) return;
        firstMonthInToolbar = enabled;
        rebuildDenseRows();
        notifyDataSetChanged();
    }

    /** Month of a photo or separator, including the currently visible separator. */
    public String getMonthLabel(int position) {
        if (position < 0 || position >= getItemCount()) return "";
        int index = isDateHeader(position) ? -denseRows.get(position) - 1 : getGalleryPosition(position);
        return dateLabel(galleryItemList.get(index).getFile().getLastModified());
    }

    private String dateLabel(long time) {
        return new SimpleDateFormat("LLLL yyyy", Locale.getDefault()).format(new Date(time));
    }
    private final WeakHashMap<View, ValueAnimator> radiusAnimators = new WeakHashMap<>();

    /** Opts grid thumbnails into edge-to-edge styling; spacing belongs to the fragment. */
    public void setDenseGrid(boolean denseGrid) {
        boolean enabled = denseGrid && itemType == Constants.GALLERY_ITEM_TYPE_GRID;
        if (this.denseGrid == enabled) return;
        this.denseGrid = enabled;
        rebuildDenseRows();
        selectedViews.clear();
        notifyDataSetChanged();
    }

    public ImageGridAdapter(List<GalleryItem> galleryItemList, int itemType) {
        this.galleryItemList = galleryItemList;
        this.itemType = itemType;
        setHasStableIds(true);
    }

    public void setGalleryItemList(List<GalleryItem> galleryItemList) {
        this.galleryItemList = galleryItemList;
        rebuildDenseRows();
    }

    @Override
    public void onViewRecycled(@NonNull GridItemViewHolder holder) {
        super.onViewRecycled(holder);
        if (holder.binding instanceof ThumbnailSquareImageViewBinding) {
            ThumbnailSquareImageViewBinding b = (ThumbnailSquareImageViewBinding) holder.binding;
            // Cancel Glide thumbnail load and free drawable to avoid flash on fast scroll
            try {
                com.particlesdevs.photoncamera.gallery.binding.CustomBinding.clearImage(b.squareImageView);
            } catch (Exception ignored) {}
            b.squareImageView.setImageDrawable(null);
            if (denseGrid || holder.denseStyled) {
                cancelSelectionAnimation(b.imageCard);
                b.imageCard.setScaleX(1f);
                b.imageCard.setScaleY(1f);
                b.imageCard.setStrokeWidth(0);
                b.imageCard.setSelected(false);
                b.selectionCircle.setSelected(false);
            }
        }
        holder.itemView.animate().cancel();
    }

    public ArrayList<GalleryItem> getSelectedItems() {
        return selectionHelper.getSelectedItems();
    }

    public void setGridAdapterCallback(GridAdapterCallback gridAdapterCallback) {
        this.gridAdapterCallback = gridAdapterCallback;
    }

    @NonNull
    @Override
    public GridItemViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
        if (viewType == DATE_HEADER_TYPE) {
            TextView header = new TextView(parent.getContext());
            header.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            header.setMinHeight(Utilities.dpToPx(58));
            header.setPadding(Utilities.dpToPx(24), Utilities.dpToPx(16),
                    Utilities.dpToPx(24), Utilities.dpToPx(16));
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setTextSize(16);
            header.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            header.setTextColor(Color.rgb(184, 184, 184));
            header.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            return new GridItemViewHolder(() -> header);
        }
        LayoutInflater layoutInflater = LayoutInflater.from(parent.getContext());
        ThumbnailSquareImageViewBinding thumbnailSquareImageViewBinding = ThumbnailSquareImageViewBinding.inflate(layoutInflater, parent, false);
        if (itemType == Constants.GALLERY_ITEM_TYPE_LINEAR || itemType == Constants.GALLERY_ITEM_TYPE_LINEAR_FOLDER) {
            FrameLayout.LayoutParams layoutParams = new FrameLayout.LayoutParams(dpToPx(70), dpToPx(70));
            layoutParams.setMargins(dpToPx(2), dpToPx(4), dpToPx(2), dpToPx(4));
            thumbnailSquareImageViewBinding.getRoot().setLayoutParams(layoutParams);
        }
        return new GridItemViewHolder(thumbnailSquareImageViewBinding);
    }

    private int dpToPx(int dp) {
        DisplayMetrics displayMetrics = Resources.getSystem().getDisplayMetrics();
        return Math.round(dp * (displayMetrics.xdpi / DisplayMetrics.DENSITY_DEFAULT));
    }

    @Override
    public void onBindViewHolder(@NonNull GridItemViewHolder holder, int position) {
        if (isDateHeader(position)) {
            int galleryPosition = -denseRows.get(position) - 1;
            ((TextView) holder.itemView).setText(dateLabel(
                    galleryItemList.get(galleryPosition).getFile().getLastModified()));
            return;
        }
        final GalleryItem galleryItem = galleryItemList.get(getGalleryPosition(position));
        if (holder.binding instanceof ThumbnailSquareImageViewBinding) {

            ThumbnailSquareImageViewBinding thumbnailSquareImageViewBinding = (ThumbnailSquareImageViewBinding) holder.binding;
            thumbnailSquareImageViewBinding.selectionCircle.setVisibility(selectionHelper.isSelectionStarted() ? View.VISIBLE : View.GONE);
            thumbnailSquareImageViewBinding.setGalleryitem(galleryItem);
            if (denseGrid) {
                androidx.core.view.ViewCompat.setTransitionName(thumbnailSquareImageViewBinding.imageCard,
                        com.particlesdevs.photoncamera.gallery.helper.GalleryTransitions.tileName(galleryItem.getFile().getId()));
            }
            if (denseGrid || holder.denseStyled) {
                bindDenseStyle(holder, thumbnailSquareImageViewBinding, galleryItem);
            }
            thumbnailSquareImageViewBinding.videoPlayOverlay.setVisibility(galleryItem.isVideo() ? View.VISIBLE : View.GONE);
            if(itemType==Constants.GALLERY_ITEM_TYPE_LINEAR_FOLDER)
            {
                thumbnailSquareImageViewBinding.thumbCaptionText.setVisibility(View.VISIBLE);
                thumbnailSquareImageViewBinding.thumbTagText.setVisibility(View.GONE);
            }
            thumbnailSquareImageViewBinding.setGalleryitemclickedlistener(new GalleryItemClickedListener() {
                @Override
                public void onItemClicked(View view, GalleryItem galleryItem) {
                    if (selectionHelper.isSelectionStarted() && itemType == Constants.GALLERY_ITEM_TYPE_GRID) {
                        selectGalleryItem(view, galleryItem, holder.getBindingAdapterPosition());
                    } else {
                        int galleryPosition = denseGrid
                                ? getGalleryPosition(holder.getBindingAdapterPosition())
                                : holder.getAbsoluteAdapterPosition();
                        if (galleryPosition != RecyclerView.NO_POSITION && gridAdapterCallback != null) {
                            gridAdapterCallback.onItemClicked(galleryPosition, view, galleryItem);
                        }
                    }
                }

                @Override
                public boolean onItemLongClicked(View view, GalleryItem galleryItem) {
                    return false;
                }
            });
        }
    }

    private void bindDenseStyle(GridItemViewHolder holder, ThumbnailSquareImageViewBinding b,
                                GalleryItem item) {
        ViewGroup.LayoutParams params = b.getRoot().getLayoutParams();
        if (params instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) params;
            if (holder.originalMargins == null) {
                holder.originalMargins = new Rect(margins.leftMargin, margins.topMargin,
                        margins.rightMargin, margins.bottomMargin);
            }
            Rect original = holder.originalMargins;
            margins.setMargins(denseGrid ? 0 : original.left, denseGrid ? 0 : original.top,
                    denseGrid ? 0 : original.right, denseGrid ? 0 : original.bottom);
            b.getRoot().setLayoutParams(margins);
        }
        if (!holder.cardStyleCaptured) {
            holder.originalElevation = b.imageCard.getCardElevation();
            holder.originalCompatPadding = b.imageCard.getUseCompatPadding();
            holder.originalCornerOverlap = b.imageCard.getPreventCornerOverlap();
            holder.cardStyleCaptured = true;
        }
        b.imageCard.setCardElevation(denseGrid ? 0 : holder.originalElevation);
        b.imageCard.setUseCompatPadding(!denseGrid && holder.originalCompatPadding);
        b.imageCard.setPreventCornerOverlap(!denseGrid && holder.originalCornerOverlap);
        // A row can be one pixel taller than its narrowest column. Fill the
        // measured card; SquareImageView still defaults to square on the first pass.
        ViewGroup.LayoutParams imageParams = b.squareImageView.getLayoutParams();
        int imageHeight = denseGrid ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT;
        if (imageParams.height != imageHeight) {
            imageParams.height = imageHeight;
            b.squareImageView.setLayoutParams(imageParams);
        }
        cancelSelectionAnimation(b.imageCard);
        boolean checked = item.isChecked();
        b.imageCard.setRadius(denseGrid ? 0 : checked ? ANIMATE_RADIUS : RESTING_RADIUS);
        b.imageCard.setScaleX(!denseGrid && checked ? SELECTION_SCALE_DOWN_FACTOR : 1f);
        b.imageCard.setScaleY(!denseGrid && checked ? SELECTION_SCALE_DOWN_FACTOR : 1f);
        b.imageCard.setStrokeColor(MaterialColors.getColor(b.imageCard, R.attr.colorPrimary, 0));
        b.imageCard.setStrokeWidth(checked ? SELECTION_STROKE_WIDTH : 0);
        b.imageCard.setSelected(checked);
        b.selectionCircle.setSelected(checked);
        b.selectionCircle.setVisibility(selectionHelper.isSelectionStarted() ? View.VISIBLE : View.GONE);
        if (holder.originalTagParams == null) {
            holder.originalTagParams = new FrameLayout.LayoutParams(
                    (FrameLayout.LayoutParams) b.thumbTagText.getLayoutParams());
        }
        if (denseGrid) {
            FrameLayout.LayoutParams tagParams = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.START);
            tagParams.setMargins(Utilities.dpToPx(6), 0, Utilities.dpToPx(6), Utilities.dpToPx(6));
            b.thumbTagText.setLayoutParams(tagParams);
            b.thumbTagText.setPadding(0, 0, 0, 0);
            b.thumbTagText.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
            b.thumbTagText.setTextSize(10);
            b.thumbTagText.setTextColor(Color.WHITE);
            b.thumbTagText.setBackground(null);
            b.thumbTagText.setShadowLayer(0, 0, 0, Color.TRANSPARENT);
        } else {
            b.thumbTagText.setLayoutParams(new FrameLayout.LayoutParams(holder.originalTagParams));
            int padding = Utilities.dpToPx(5);
            b.thumbTagText.setPadding(padding, padding, padding, padding);
            b.thumbTagText.setTextAlignment(View.TEXT_ALIGNMENT_TEXT_END);
            b.thumbTagText.setTextSize(12);
            b.thumbTagText.setTextAppearance(R.style.BoldTextWithShadow);
            if (checked && !selectedViews.contains(b.imageCard)) selectedViews.add(b.imageCard);
        }
        holder.denseStyled = denseGrid;
    }

    private void cancelSelectionAnimation(View view) {
        view.animate().cancel();
        ValueAnimator animator = radiusAnimators.remove(view);
        if (animator != null) animator.cancel();
    }

    @Override
    public void onBindViewHolder(@NonNull GridItemViewHolder holder, int position, @NonNull List<Object> payloads) {
        if (payloads.contains(PAYLOAD_SELECTION)) {
            // Selection-only change: refresh the selection visuals without
            // re-running the DataBinding executes, which would re-request
            // every thumbnail. Positions are adapter positions (dense date
            // headers included), so resolve through getGalleryPosition.
            if (holder.binding instanceof ThumbnailSquareImageViewBinding && !isDateHeader(position)) {
                ThumbnailSquareImageViewBinding binding = (ThumbnailSquareImageViewBinding) holder.binding;
                int galleryPosition = getGalleryPosition(position);
                GalleryItem item = galleryPosition >= 0 && galleryItemList != null
                        && galleryPosition < galleryItemList.size()
                        ? galleryItemList.get(galleryPosition) : null;
                boolean checked = item != null && item.isChecked();
                binding.selectionCircle.setVisibility(selectionHelper.isSelectionStarted() ? View.VISIBLE : View.GONE);
                binding.selectionCircle.setSelected(checked);
                if (denseGrid) {
                    binding.imageCard.setSelected(checked);
                    binding.imageCard.setStrokeColor(MaterialColors.getColor(binding.imageCard, R.attr.colorPrimary, 0));
                    binding.imageCard.setStrokeWidth(checked ? SELECTION_STROKE_WIDTH : 0);
                }
            }
            return;
        }
        super.onBindViewHolder(holder, position, payloads);
    }

    private void selectView(View view, int position) {
        selectedViews.add(view);
        animatedSelect(view, true);
        Vibration vibration = PhotonCamera.getVibration();
        if (vibration != null) vibration.select();
        if (gridAdapterCallback != null) gridAdapterCallback.onImageSelectionChanged(selectedViews.size());
        if (selectedViews.size() == 1) {
            // Selection just started: every cell shows its (empty) circle, so
            // the whole grid must be invalidated - with the selection payload
            // only, so no thumbnail is re-requested.
            notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
        } else {
            notifySelectionChanged(position);
        }
    }

    private void deselectView(View view, int position) {
        selectedViews.remove(view);
        animatedSelect(view, false);
        Vibration vibration = PhotonCamera.getVibration();
        if (vibration != null) vibration.deselect();
        if (selectionHelper.isEmpty()) {
            // Last item deselected: reset the selection state and hide every
            // circle. onImageSelectionStopped() then sees an idle adapter and
            // only restores the chrome.
            selectionHelper.deselectAll();
            if (gridAdapterCallback != null) gridAdapterCallback.onImageSelectionStopped();
            notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
        } else {
            if (gridAdapterCallback != null) gridAdapterCallback.onImageSelectionChanged(selectedViews.size());
            notifySelectionChanged(position);
        }
    }

    private void notifySelectionChanged(int position) {
        if (position >= 0 && position < getItemCount()) {
            notifyItemChanged(position, PAYLOAD_SELECTION);
        } else {
            // Position unknown: still avoid a full rebind, the payload pass is
            // limited to the selection circle.
            notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
        }
    }

    public void deselectAll() {
        // Navigation also stops selection. Rebinding an already-unselected grid
        // clears/reloads its thumbnails just as the shared transition captures them.
        if (selectionHelper.isEmpty() && !selectionHelper.isSelectionStarted() && selectedViews.isEmpty()) return;
        selectionHelper.deselectAll();
        for (View view : selectedViews) animatedSelect(view, false);
        selectedViews.clear();
        notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
    }

    @Override
    public int getItemCount() {
        return denseGrid ? denseRows.size() : galleryItemList != null ? galleryItemList.size() : 0;
    }

    @Override
    public long getItemId(int position) {
        if (isDateHeader(position)) {
            int galleryPosition = -denseRows.get(position) - 1;
            // Allocated separately: archive images already use negative stable IDs.
            return headerIds.get(galleryItemList.get(galleryPosition).getFile().getId());
        }
        position = getGalleryPosition(position);
        if (galleryItemList != null && position >= 0 && position < galleryItemList.size()) {
            GalleryItem item = galleryItemList.get(position);
            // Image and video MediaStore id spaces can collide: fold the
            // content URI (images vs videos table) into the stable id.
            if (item != null && item.getFile() != null) {
                if (item.getFile().getFileUri() != null) {
                    return (((long) item.getFile().getFileUri().hashCode()) << 32)
                            | (item.getFile().getId() & 0xffffffffL);
                }
                return item.getFile().getId();
            }
        }
        return position;
    }

    @Override
    public int getItemViewType(int position) {
        return isDateHeader(position) ? DATE_HEADER_TYPE : itemType;
    }

    /** Apply a drag's fixed selection state, including off-screen items and skipping headers. */
    public void setSelectionRange(int fromPosition, int toPosition, boolean selected) {
        if (itemType != Constants.GALLERY_ITEM_TYPE_GRID) return;
        int start = Math.max(0, Math.min(fromPosition, toPosition));
        int end = Math.min(getItemCount() - 1, Math.max(fromPosition, toPosition));
        boolean changed = false;
        for (int position = start; position <= end; position++) {
            int index = getGalleryPosition(position);
            if (index == RecyclerView.NO_POSITION) continue;
            GalleryItem item = galleryItemList.get(index);
            if (item.isChecked() != selected) {
                if (selected) selectionHelper.selectItem(item);
                else selectionHelper.deselectItem(item);
                changed = true;
            }
        }
        if (!changed) return;
        if (selectionHelper.isEmpty()) {
            selectionHelper.deselectAll();
            if (gridAdapterCallback != null) gridAdapterCallback.onImageSelectionStopped();
        } else if (gridAdapterCallback != null) {
            gridAdapterCallback.onImageSelectionChanged(selectionHelper.getSelectedItems().size());
        }
        notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
    }

    public boolean selectGalleryItem(View view, GalleryItem item, int position) {
        if (itemType == Constants.GALLERY_ITEM_TYPE_GRID) {
            if (denseGrid) {
                selectionHelper.toggleSelection(item);
                if (selectionHelper.isEmpty()) {
                    selectionHelper.deselectAll();
                    if (gridAdapterCallback != null) gridAdapterCallback.onImageSelectionStopped();
                } else if (gridAdapterCallback != null) {
                    gridAdapterCallback.onImageSelectionChanged(selectionHelper.getSelectedItems().size());
                }
                // Bind every visible circle; selection is model-owned, never tied to recycled views.
                // The payload pass refreshes the dense selection visuals (circle + stroke)
                // without re-requesting thumbnails.
                notifyItemRangeChanged(0, getItemCount(), PAYLOAD_SELECTION);
                return true;
            }
            if (selectionHelper.toggleSelection(item)) {
                selectView(view, position);
            } else {
                deselectView(view, position);
            }
            return true;
        }
        return false;
    }


    public interface GridAdapterCallback {
        void onItemClicked(int position, View view, GalleryItem galleryItem);

        void onImageSelectionChanged(int numOfSelectedFiles);

        void onImageSelectionStopped();
    }

    public static class GridItemViewHolder extends RecyclerView.ViewHolder {
        private final ViewBinding binding;
        private Rect originalMargins;
        private FrameLayout.LayoutParams originalTagParams;
        private boolean denseStyled;
        private boolean cardStyleCaptured;
        private float originalElevation;
        private boolean originalCompatPadding;
        private boolean originalCornerOverlap;

        public GridItemViewHolder(ViewBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }

        public ViewBinding getBinding() {
            return binding;
        }
    }

    private void animatedSelect(View view, boolean select) {
        cancelSelectionAnimation(view);
        view.animate().setDuration(Motion.durationShort4(view.getContext()))
                .setInterpolator(Motion.emphasized(view.getContext()))
                .scaleX(select ? SELECTION_SCALE_DOWN_FACTOR : 1f).scaleY(select ? SELECTION_SCALE_DOWN_FACTOR : 1f);
        MaterialCardView card = (MaterialCardView) view;
        card.setStrokeColor(MaterialColors.getColor(card, R.attr.colorPrimary, 0));
        card.setStrokeWidth(select ? SELECTION_STROKE_WIDTH : 0);
        final ValueAnimator animator = ValueAnimator.ofFloat(select ? RESTING_RADIUS : ANIMATE_RADIUS, select ? ANIMATE_RADIUS : RESTING_RADIUS);
        animator.setDuration(Motion.durationShort4(view.getContext()));
        animator.setInterpolator(Motion.emphasized(view.getContext()));
        animator.addUpdateListener(animation -> {
                    float value = (float) animation.getAnimatedValue();
                    card.setRadius(value);
                });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (radiusAnimators.get(view) == animation) radiusAnimators.remove(view);
            }
        });
        radiusAnimators.put(view, animator);
        animator.start();
    }
}