package com.particlesdevs.photoncamera.gallery.ui.fragments;

import android.animation.ValueAnimator;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.OnBackPressedDispatcher;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.TooltipCompat;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.particlesdevs.photoncamera.util.BlurSupport;
import com.particlesdevs.photoncamera.circularbarlib.util.Motion;
import androidx.core.view.OneShotPreDrawListener;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.navigation.NavController;
import androidx.navigation.NavDestination;
import androidx.navigation.Navigation;
import androidx.navigation.fragment.NavHostFragment;
import androidx.recyclerview.widget.RecyclerView;

import com.particlesdevs.photoncamera.gallery.ui.DeleteFeedback;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.control.Vibration;
import com.particlesdevs.photoncamera.databinding.FragmentGalleryImageLibraryBinding;
import com.particlesdevs.photoncamera.gallery.adapters.DragSelectionItemTouchListener;
import com.particlesdevs.photoncamera.gallery.adapters.ImageGridAdapter;
import com.particlesdevs.photoncamera.gallery.files.GalleryFileOperations;
import com.particlesdevs.photoncamera.gallery.files.ImageFile;
import com.particlesdevs.photoncamera.gallery.files.MediaFile;
import com.particlesdevs.photoncamera.gallery.helper.Constants;
import com.particlesdevs.photoncamera.gallery.helper.GalleryRawReprocessor;
import com.particlesdevs.photoncamera.gallery.helper.GalleryShare;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;
import com.particlesdevs.photoncamera.gallery.ui.RawQueueProgress;
import com.particlesdevs.photoncamera.databinding.GalleryRawQueueBubbleBinding;
import com.particlesdevs.photoncamera.gallery.viewmodel.GalleryViewModel;
import com.particlesdevs.photoncamera.ui.widget.FabPressSpring;
import com.particlesdevs.photoncamera.util.SystemBarsHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;


public class ImageLibraryFragment extends Fragment implements ImageGridAdapter.GridAdapterCallback {
    private static final String TAG = ImageViewerFragment.class.getSimpleName();
    private FragmentGalleryImageLibraryBinding fragmentGalleryImageLibraryBinding;
    private NavController navController;
    private ImageGridAdapter imageGridAdapter;
    private RecyclerView recyclerView;
    private DragSelectionItemTouchListener dragSelection;
    private com.particlesdevs.photoncamera.gallery.effects.GalleryColorBackdrop colorBackdrop;
    private List<GalleryItem> galleryItems;
    private GalleryViewModel viewModel;
    private Vibration vibration;
    private GalleryRawReprocessor rawReprocessor;
    private OneShotPreDrawListener pendingBarMorph;
    private ValueAnimator barMorph;
    private List<GalleryItem> sourceItems = new ArrayList<>();
    private int columns = 5;
    private boolean newestFirst = true;
    private String searchQuery = "";
    private String albumTitle;
    private String displayedAlbumTitle;
    private NavController.OnDestinationChangedListener destinationListener;


    @Override
    public void onCreate(@Nullable Bundle state) {
        super.onCreate(state);
        com.particlesdevs.photoncamera.gallery.helper.GalleryTransitions.configure(this);
        androidx.core.app.SharedElementCallback mapping = new androidx.core.app.SharedElementCallback() {
            @Override public void onMapSharedElements(List<String> names, java.util.Map<String, View> elements) {
                if (names.isEmpty()) return;
                View tile = transitionTile();
                elements.clear();
                if (isTransitionTileReady(tile)) elements.put(names.get(0), tile);
            }
        };
        setEnterSharedElementCallback(mapping);
        setExitSharedElementCallback(mapping);
    }

    private int transitionPosition() {
        if (viewModel == null || imageGridAdapter == null || galleryItems == null) return RecyclerView.NO_POSITION;
        Long id = viewModel.getTransitionImageId();
        if (id != null) {
            for (int index = 0; index < galleryItems.size(); index++) {
                if (galleryItems.get(index).getFile().getId() == id) {
                    return imageGridAdapter.getAdapterPositionForGallery(index);
                }
            }
        }
        return RecyclerView.NO_POSITION;
    }

    private View transitionTile() {
        int position = transitionPosition();
        if (position == RecyclerView.NO_POSITION || recyclerView == null) return null;
        RecyclerView.ViewHolder holder = recyclerView.findViewHolderForAdapterPosition(position);
        return holder == null ? null : holder.itemView.findViewById(R.id.image_card);
    }

    private boolean isTransitionTileReady(View tile) {
        if (tile == null) return false;
        android.widget.ImageView image = tile.findViewById(R.id.square_image_view);
        return image != null && image.getDrawable() != null;
    }

    private void awaitTransitionThumbnail(long deadline) {
        if (fragmentGalleryImageLibraryBinding == null) return;
        View tile = transitionTile();
        if (tile == null || isTransitionTileReady(tile)
                || android.os.SystemClock.uptimeMillis() >= deadline) {
            startPostponedEnterTransition();
            return;
        }
        // Glide can complete after layout. Don't morph to an empty card and then
        // reveal its bitmap with a flash when the request completes.
        androidx.core.view.OneShotPreDrawListener.add(recyclerView, () -> awaitTransitionThumbnail(deadline));
        androidx.core.view.ViewCompat.postInvalidateOnAnimation(recyclerView);
    }

    private void prepareTileTransition() {
        // Restore the previous grid viewport first; don't move a visible source tile
        // to the top just because holders haven't been laid out yet.
        long deadline = android.os.SystemClock.uptimeMillis() + 600;
        androidx.core.view.OneShotPreDrawListener.add(recyclerView, () -> {
            int position = transitionPosition();
            if (position != RecyclerView.NO_POSITION && transitionTile() == null) {
                ((androidx.recyclerview.widget.GridLayoutManager) recyclerView.getLayoutManager())
                        .scrollToPositionWithOffset(position, 0);
                androidx.core.view.OneShotPreDrawListener.add(recyclerView, () -> awaitTransitionThumbnail(deadline));
                recyclerView.requestLayout();
            } else {
                awaitTransitionThumbnail(deadline);
            }
        });
        recyclerView.requestLayout();
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        postponeEnterTransition(700, java.util.concurrent.TimeUnit.MILLISECONDS);
        fragmentGalleryImageLibraryBinding = DataBindingUtil.inflate(inflater, R.layout.fragment_gallery_image_library, container, false);
        navController = NavHostFragment.findNavController(this);
        destinationListener = (controller, destination, arguments) -> onImageSelectionStopped();
        navController.addOnDestinationChangedListener(destinationListener);
        if (savedInstanceState != null) {
            columns = savedInstanceState.getInt("columns", 5);
            newestFirst = savedInstanceState.getBoolean("newestFirst", true);
            searchQuery = savedInstanceState.getString("searchQuery", "");
            albumTitle = savedInstanceState.getString("albumTitle");
        }
        OnBackPressedCallback back = new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (imageGridAdapter != null && !imageGridAdapter.getSelectedItems().isEmpty()) {
                    onImageSelectionStopped();
                } else if (!navController.navigateUp()) {
                    requireActivity().finish();
                }
            }
        };
        requireActivity().getOnBackPressedDispatcher().addCallback(getViewLifecycleOwner(), back);
        return fragmentGalleryImageLibraryBinding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        vibration = PhotonCamera.getVibration();
        // Keep the grid and FABs above the transparent navigation bar.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(view, (v, insets) -> {
            // The viewer hides the status bar while this grid is still animating.
            // Reserve its inset even then so the shared tile does not jump mid-morph.
            androidx.core.graphics.Insets bars = insets.getInsetsIgnoringVisibility(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars()
                            | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        androidx.core.view.ViewCompat.requestApplyInsets(view);
        FabPressSpring.attach(fragmentGalleryImageLibraryBinding.settingsFab);
        viewModel = new ViewModelProvider(requireActivity()).get(GalleryViewModel.class);
        rawReprocessor = new ViewModelProvider(requireActivity()).get(GalleryRawReprocessor.class);
        getParentFragmentManager().setFragmentResultListener(DeleteFeedback.RESULT_KEY, getViewLifecycleOwner(),
                (key, result) -> showDeleteFeedback(result.getString(DeleteFeedback.MESSAGE)));
        rawReprocessor.getState().observe(getViewLifecycleOwner(), state -> {
            renderBubble(state);
            updateRawBatchAction();
        });
        updateRawBatchAction();
        recyclerView = fragmentGalleryImageLibraryBinding.imageGridRv;
        androidx.recyclerview.widget.GridLayoutManager grid =
                new androidx.recyclerview.widget.GridLayoutManager(requireContext(), columns);
        grid.setSpanSizeLookup(new androidx.recyclerview.widget.GridLayoutManager.SpanSizeLookup() {
            @Override public int getSpanSize(int position) {
                return imageGridAdapter != null && imageGridAdapter.isDateHeader(position)
                        ? grid.getSpanCount() : 1;
            }
        });
        recyclerView.setLayoutManager(grid);
        recyclerView.addItemDecoration(new RecyclerView.ItemDecoration() {
            @Override public void getItemOffsets(@NonNull android.graphics.Rect out,
                    @NonNull View child, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
                int position = parent.getChildAdapterPosition(child);
                if (position == RecyclerView.NO_POSITION || imageGridAdapter == null
                        || imageGridAdapter.isDateHeader(position)) return;
                int span = grid.getSpanSizeLookup().getSpanIndex(position, columns);
                int gap = Math.round(2 * getResources().getDisplayMetrics().density);
                out.left = span * gap / columns;
                out.right = gap - (span + 1) * gap / columns;
                out.bottom = gap;
            }
        });
        recyclerView.setHasFixedSize(true);
        recyclerView.setItemViewCacheSize(10); //trial
        dragSelection = new DragSelectionItemTouchListener(requireContext(), new DragSelectionItemTouchListener.Callback() {
            private boolean select;

            @Override public boolean onSelectionStarted(int position) {
                if (imageGridAdapter == null) return false;
                int index = imageGridAdapter.getGalleryPosition(position);
                if (index == RecyclerView.NO_POSITION) return false;
                select = !galleryItems.get(index).isChecked();
                imageGridAdapter.setSelectionRange(position, position, select);
                return true;
            }

            @Override public void onSelectionRange(int fromPosition, int toPosition) {
                if (imageGridAdapter != null) imageGridAdapter.setSelectionRange(fromPosition, toPosition, select);
            }
        });
        recyclerView.addOnItemTouchListener(dragSelection);
        colorBackdrop = new com.particlesdevs.photoncamera.gallery.effects.GalleryColorBackdrop(view, recyclerView);
        observeAllMediaFiles();
        viewModel.getUpdatePending().observe(getViewLifecycleOwner(),this::onUpdatePending);
        initListeners();
    }

    private void observeAllMediaFiles() {
        viewModel.getCurrentFolderImages().observe(getViewLifecycleOwner(), this::initImageAdapter);
    }

    private void onUpdatePending(Boolean pending) {
        if (pending) {
            // Re-enumerate off the main thread; the current folder follows once
            // the fresh folder lists have been published.
            viewModel.fetchAllMedia(() -> {
                viewModel.setCurrentFolderImages(viewModel.getAllSelectedImageFolder().getValue());
                viewModel.setUpdatePending(false);
            });
        }
    }

    private void initImageAdapter(List<GalleryItem> items) {
        if (items == null) return;
        sourceItems = items;
        renderPhotos(imageGridAdapter != null && java.util.Objects.equals(displayedAlbumTitle, albumTitle));
    }

    private void renderPhotos() {
        renderPhotos(false);
    }

    private void renderPhotos(boolean keepViewport) {
        // A queue completion may publish a new file list after the bubble has disappeared.
        // Keep the same visible photo row, even if a new JPEG sorts ahead of it.
        androidx.recyclerview.widget.GridLayoutManager grid =
                (androidx.recyclerview.widget.GridLayoutManager) recyclerView.getLayoutManager();
        Long anchorId = null;
        int anchorOffset = 0;
        if (keepViewport) {
            int position = grid.findFirstVisibleItemPosition();
            if (imageGridAdapter.isDateHeader(position)) position++;
            int index = imageGridAdapter.getGalleryPosition(position);
            View anchor = grid.findViewByPosition(position);
            if (anchor != null && index != RecyclerView.NO_POSITION) {
                anchorId = galleryItems.get(index).getFile().getId();
                anchorOffset = grid.getDecoratedTop(anchor) - recyclerView.getPaddingTop();
            }
        }
        displayedAlbumTitle = albumTitle;
        if (dragSelection != null) dragSelection.finish();
        onImageSelectionStopped();
        galleryItems = sourceItems.stream().filter(item -> item.getFile().getDisplayName()
                .toLowerCase(java.util.Locale.ROOT).contains(searchQuery.toLowerCase(java.util.Locale.ROOT)))
                .collect(Collectors.toCollection(ArrayList::new));
        java.util.Comparator<GalleryItem> order = java.util.Comparator.comparingLong(item -> item.getFile().getLastModified());
        galleryItems.sort(newestFirst ? order.reversed() : order);
        imageGridAdapter = new ImageGridAdapter(galleryItems, Constants.GALLERY_ITEM_TYPE_GRID);
        imageGridAdapter.setFirstMonthInToolbar(true);
        imageGridAdapter.setDenseGrid(true);
        imageGridAdapter.setGridAdapterCallback(this);
        recyclerView.setAdapter(imageGridAdapter);
        fragmentGalleryImageLibraryBinding.galleryEmpty.setVisibility(galleryItems.isEmpty() ? View.VISIBLE : View.GONE);
        fragmentGalleryImageLibraryBinding.galleryTitle.setText(albumTitle == null ? getString(R.string.gallery_photos) : albumTitle);
        updateRawBatchAction();
        if (anchorId != null) {
            for (int i = 0; i < galleryItems.size(); i++) {
                if (galleryItems.get(i).getFile().getId() == anchorId.longValue()) {
                    grid.scrollToPositionWithOffset(imageGridAdapter.getAdapterPositionForGallery(i), anchorOffset);
                    break;
                }
            }
        }
        if (!keepViewport) prepareTileTransition();
    }

    private void showAlbums() {
        List<GalleryItem> folders = viewModel.getSelectedDisplayFolders().getValue();
        if (folders == null || folders.isEmpty()) return;
        String[] names = folders.stream().map(GalleryItem::getDisplayName).toArray(String[]::new);
        // Localize only the synthetic first album, never the folder names used for selection.
        names[0] = getString(R.string.gallery_all_media);
        BlurSupport.show(new MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.gallery_albums)
                .setItems(names, (dialog, which) -> {
                    if (vibration != null) vibration.confirm();
                    albumTitle = which == 0 ? null : names[which];
                    viewModel.setCurrentFolderImages(folders.get(which));
                }).create());
    }

    private void showGridOptions(View anchor) {
        androidx.appcompat.widget.PopupMenu menu = new androidx.appcompat.widget.PopupMenu(requireContext(), anchor);
        menu.getMenu().add(0, 1, 0, R.string.gallery_newest).setCheckable(true).setChecked(newestFirst);
        menu.getMenu().add(0, 2, 1, R.string.gallery_oldest).setCheckable(true).setChecked(!newestFirst);
        for (int count = 3; count <= 5; count++) {
            menu.getMenu().add(1, count + 10, count, getString(R.string.gallery_columns, count))
                    .setCheckable(true).setChecked(columns == count);
        }
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() < 10) {
                newestFirst = item.getItemId() == 1;
                renderPhotos();
            } else {
                columns = item.getItemId() - 10;
                ((androidx.recyclerview.widget.GridLayoutManager) recyclerView.getLayoutManager()).setSpanCount(columns);
                recyclerView.invalidateItemDecorations();
            }
            return true;
        });
        menu.show();
    }

    private void initListeners() {
        FragmentGalleryImageLibraryBinding binding = fragmentGalleryImageLibraryBinding;
        binding.selectionClose.setOnClickListener(v -> {
            if (vibration != null) vibration.deselect();
            onImageSelectionStopped();
        });
        binding.selectionAll.setOnClickListener(v -> {
            if (imageGridAdapter != null) {
                imageGridAdapter.setSelectionRange(0, imageGridAdapter.getItemCount() - 1, true);
            }
        });
        binding.selectionShare.setOnClickListener(this::shareSelection);
        binding.selectionDelete.setOnClickListener(this::deleteSelection);
        binding.selectionCompare.setOnClickListener(this::compareSelection);
        binding.selectionReprocess.setOnClickListener(this::reprocessSelection);
        fragmentGalleryImageLibraryBinding.settingsFab.setOnClickListener(anchor -> {
            androidx.appcompat.widget.PopupMenu menu = new androidx.appcompat.widget.PopupMenu(requireContext(), anchor);
            menu.getMenu().add(R.string.settings);
            menu.setOnMenuItemClickListener(item -> { onSettingsFabClicked(anchor); return true; });
            menu.show();
        });
        fragmentGalleryImageLibraryBinding.galleryDensity.setOnClickListener(this::showGridOptions);
        fragmentGalleryImageLibraryBinding.galleryAlbumsTab.setOnClickListener(v -> showAlbums());
        fragmentGalleryImageLibraryBinding.galleryPhotosTab.setOnClickListener(v -> {
            albumTitle = null;
            GalleryItem all = viewModel.getAllSelectedImageFolder().getValue();
            if (all != null) viewModel.setCurrentFolderImages(all);
        });
        androidx.appcompat.widget.SearchView search = fragmentGalleryImageLibraryBinding.gallerySearchField;
        fragmentGalleryImageLibraryBinding.gallerySearch.setOnClickListener(v -> {
            boolean opening = search.getVisibility() != View.VISIBLE;
            if (vibration != null) vibration.toggle(opening);
            search.setVisibility(opening ? View.VISIBLE : View.GONE);
            if (opening) search.requestFocus();
            else { search.setQuery("", false); search.clearFocus(); }
        });
        search.setOnQueryTextListener(new androidx.appcompat.widget.SearchView.OnQueryTextListener() {
            @Override public boolean onQueryTextSubmit(String query) { search.clearFocus(); return true; }
            @Override public boolean onQueryTextChange(String query) {
                searchQuery = query;
                renderPhotos();
                return true;
            }
        });
        if (!searchQuery.isEmpty()) {
            search.setVisibility(View.VISIBLE);
            search.setQuery(searchQuery, false);
        }
    }

    private List<MediaFile> getSelectedRawFiles() {
        if (imageGridAdapter == null) return new ArrayList<>();
        return imageGridAdapter.getSelectedItems().stream()
                .map(GalleryItem::getFile)
                .filter(GalleryRawReprocessor::isRaw)
                .collect(Collectors.toList());
    }

    private void updateRawBatchAction() {
        if (fragmentGalleryImageLibraryBinding == null) return;
        int rawCount = getSelectedRawFiles().size();
        View action = fragmentGalleryImageLibraryBinding.selectionReprocess;
        action.setVisibility(rawCount > 0 ? View.VISIBLE : View.GONE);
        boolean enabled = rawCount > 0 && rawReprocessor != null && !rawReprocessor.isRunning();
        action.setEnabled(enabled);
        action.setAlpha(enabled ? 1f : 0.38f);
        String label = getResources().getQuantityString(
                R.plurals.gallery_reprocess_selected_raw, rawCount, rawCount);
        action.setContentDescription(label);
        TooltipCompat.setTooltipText(action, label);
    }

    private void reprocessSelection(View view) {
        if (rawReprocessor == null || rawReprocessor.isRunning()) return;
        List<MediaFile> rawFiles = getSelectedRawFiles();
        if (!rawFiles.isEmpty() && rawReprocessor.start(rawFiles)) {
            onImageSelectionStopped();
        }
        updateRawBatchAction();
    }

    private void compareSelection(View view) {
        if (imageGridAdapter.getSelectedItems().stream().anyMatch(item -> item.getFile().isBurstArchive())) return;
        List<GalleryItem> selectedItems = imageGridAdapter.getSelectedItems();
        if (selectedItems.size() == 2
                && (selectedItems.get(0).isVideo() || selectedItems.get(1).isVideo())) {
            if (vibration != null) vibration.reject();
            Toast.makeText(getContext(), R.string.gallery_compare_photos_only, Toast.LENGTH_SHORT).show();
            return;
        }
        if (selectedItems.size() == 2) {
            if (vibration != null) vibration.confirm();
            NavController navController = Navigation.findNavController(view);
            Bundle b = new Bundle(2);
            int image1pos = sourceItems.indexOf(selectedItems.get(0));
            int image2pos = sourceItems.indexOf(selectedItems.get(1));
            b.putInt(Constants.IMAGE1_KEY, image1pos);
            b.putInt(Constants.IMAGE2_KEY, image2pos);
            navController.navigate(R.id.action_imageLibraryFragment_to_imageCompareFragment, b);
        } else if (vibration != null) {
            vibration.reject();
        }
    }

    private void deleteSelection(View view) {
        List<GalleryItem> filesToDelete = imageGridAdapter.getSelectedItems();
        String numOfFiles = String.valueOf(filesToDelete.size());
        String totalFileSize = android.text.format.Formatter.formatShortFileSize(requireContext(), filesToDelete.stream().mapToLong(value -> value.getFile().getSize()).sum());
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(getContext());
        BlurSupport.show(builder
                .setMessage(getContext().getString(R.string.sure_delete_multiple, numOfFiles, totalFileSize))
                .setTitle(android.R.string.dialog_alert_title)
                .setIcon(R.drawable.ic_delete)
                .setNegativeButton(R.string.cancel, (dialog, which) -> dialog.dismiss())
                .setPositiveButton(R.string.yes, (dialog, which) -> {
                    if (vibration != null) vibration.confirm();
                    GalleryFileOperations.deleteImageFiles(getActivity(), filesToDelete.stream().map(galleryItem -> (ImageFile) galleryItem.getFile()).collect(Collectors.toList()), this::handleImagesDeletedCallback);
                })
                .create());
    }

    private void shareSelection(View view) {
        if (vibration != null) vibration.confirm();
        Intent shareIntent = GalleryShare.createIntent(imageGridAdapter.getSelectedItems().stream()
                .map(GalleryItem::getFile).collect(Collectors.toList()));
        startActivity(Intent.createChooser(shareIntent, null));
    }

    private void onSettingsFabClicked(View view) {
        if (vibration != null) vibration.confirm();
        NavController navController = Navigation.findNavController(view);
        navController.navigate(R.id.action_imageLibraryFragment_to_gallerySettingsFragment);
        if (imageGridAdapter != null) imageGridAdapter.deselectAll();
    }

    @Override
    public void onItemClicked(int position, View view, GalleryItem galleryItem) {
        if (navController.getCurrentDestination() == null
                || navController.getCurrentDestination().getId() != R.id.imageLibraryFragment) return;
        if (vibration != null) vibration.confirm();
        Bundle b = new Bundle();
        b.putInt(Constants.IMAGE_POSITION_KEY, sourceItems.indexOf(galleryItem));
        NavController navController = Navigation.findNavController(view);
        viewModel.setTransitionImageId(galleryItem.getFile().getId());
        androidx.navigation.fragment.FragmentNavigator.Extras extras =
                new androidx.navigation.fragment.FragmentNavigator.Extras.Builder()
                        .addSharedElement(view, com.particlesdevs.photoncamera.gallery.helper.GalleryTransitions.PHOTO).build();
        navController.navigate(R.id.action_imageLibraryFragment_to_imageViewerFragment, b, null, extras);
//            navController.setGraph(navController.getGraph(), b);
    }

    private void cancelBarMorph() {
        if (pendingBarMorph != null) {
            pendingBarMorph.removeListener();
            pendingBarMorph = null;
        }
        if (barMorph != null) {
            barMorph.cancel();
            barMorph = null;
        }
    }

    /** Morph only on mode changes, starting from the current footprint if interrupted. */
    private void showSelectionControls(boolean selecting) {
        FragmentGalleryImageLibraryBinding binding = fragmentGalleryImageLibraryBinding;
        if (binding.getButtonsVisible() == selecting) return;
        View from = selecting ? binding.galleryNavigation : binding.gallerySelectionBar;
        View to = selecting ? binding.gallerySelectionBar : binding.galleryNavigation;
        float width = from.getWidth() * from.getScaleX();
        float height = from.getHeight() * from.getScaleY();
        cancelBarMorph();
        from.setScaleX(1f);
        from.setScaleY(1f);
        from.setTranslationY(0f);
        binding.setButtonsVisible(selecting);
        binding.executePendingBindings();
        if (!to.isAttachedToWindow() || width <= 0 || height <= 0) return;
        // A previously GONE bar needs its new measured width (including side insets).
        pendingBarMorph = OneShotPreDrawListener.add(to, () -> {
            pendingBarMorph = null;
            if (to.getWidth() <= 0 || to.getHeight() <= 0) return;
            float startX = width / to.getWidth();
            float startY = height / to.getHeight();
            barMorph = ValueAnimator.ofFloat(0f, 1f);
            barMorph.setDuration(Motion.durationMedium2(to.getContext()));
            barMorph.setInterpolator(Motion.emphasized(to.getContext()));
            barMorph.addUpdateListener(anim -> {
                float remaining = 1f - (float) anim.getAnimatedValue();
                to.setScaleX(1f + (startX - 1f) * remaining);
                to.setScaleY(1f + (startY - 1f) * remaining);
                to.setTranslationY(to.getHeight() * (1f - to.getScaleY()) / 2f);
            });
            barMorph.start();
        });
    }

    @Override
    public void onImageSelectionChanged(int numOfSelectedFiles) {
        FragmentGalleryImageLibraryBinding binding = fragmentGalleryImageLibraryBinding;
        showSelectionControls(true);
        binding.selectionCount.setText(getString(R.string.gallery_selected_count, numOfSelectedFiles));
        boolean canCompare = numOfSelectedFiles == 2 && imageGridAdapter.getSelectedItems().stream()
                .noneMatch(item -> item.getFile().isBurstArchive());
        binding.selectionCompare.setEnabled(canCompare);
        binding.selectionCompare.setAlpha(canCompare ? 1f : 0.38f);
        updateRawBatchAction();
    }

    @Override
    public void onImageSelectionStopped() {
        if (imageGridAdapter != null) imageGridAdapter.deselectAll();
        if (fragmentGalleryImageLibraryBinding != null) {
            showSelectionControls(false);
            updateRawBatchAction();
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("columns", columns);
        state.putBoolean("newestFirst", newestFirst);
        state.putString("searchQuery", searchQuery);
        state.putString("albumTitle", albumTitle);
    }

    @Override
    public void onDestroyView() {
        if (colorBackdrop != null) {
            colorBackdrop.close();
            colorBackdrop = null;
        }
        if (dragSelection != null) {
            dragSelection.finish();
            recyclerView.removeOnItemTouchListener(dragSelection);
            dragSelection = null;
        }
        if (destinationListener != null) navController.removeOnDestinationChangedListener(destinationListener);
        cancelBarMorph();
        deleteFeedbackHandler.removeCallbacks(clearDeleteFeedback);
        deleteMessage = null;
        if (imageGridAdapter != null) imageGridAdapter.deselectAll();
        recyclerView.setAdapter(null);
        imageGridAdapter = null;
        fragmentGalleryImageLibraryBinding = null;
        super.onDestroyView();
    }

    private String deleteMessage;
    // The bubble may already be detached when onDestroyView cancels the timeout.
    private final Handler deleteFeedbackHandler = new Handler(Looper.getMainLooper());
    private final Runnable clearDeleteFeedback = () -> {
        deleteMessage = null;
        renderBubble(rawReprocessor.getState().getValue());
    };

    private void showDeleteFeedback(String message) {
        if (message == null || fragmentGalleryImageLibraryBinding == null) return;
        deleteFeedbackHandler.removeCallbacks(clearDeleteFeedback);
        deleteMessage = message;
        renderBubble(rawReprocessor.getState().getValue());
        deleteFeedbackHandler.postDelayed(clearDeleteFeedback, DeleteFeedback.durationMillis(requireContext()));
    }

    private void renderBubble(GalleryRawReprocessor.State state) {
        if (fragmentGalleryImageLibraryBinding == null) return;
        GalleryRawQueueBubbleBinding bubble = fragmentGalleryImageLibraryBinding.libraryRawQueue;
        boolean running = state != null && state.running;
        bubble.getRoot().setVisibility(running || deleteMessage != null ? View.VISIBLE : View.GONE);
        bubble.deleteFeedback.setText(deleteMessage);
        bubble.deleteFeedback.setVisibility(deleteMessage != null ? View.VISIBLE : View.GONE);
        int progressVisibility = running ? View.VISIBLE : View.GONE;
        bubble.queueTitle.setVisibility(progressVisibility);
        bubble.queueFile.setVisibility(progressVisibility);
        bubble.queueProgress.setVisibility(progressVisibility);
        if (running) RawQueueProgress.bind(bubble.queueTitle, bubble.queueFile, bubble.queueProgress, state);
    }

    public void handleImagesDeletedCallback(boolean isDeleted) {
        if (isDeleted) {
            if (vibration != null) vibration.confirm();
            List<GalleryItem> filesToDelete = imageGridAdapter.getSelectedItems();

            String numOfFiles = String.valueOf(filesToDelete.size());
            String totalFileSize = android.text.format.Formatter.formatShortFileSize(requireContext(), filesToDelete.stream().mapToLong(value -> value.getFile().getSize()).sum());
            sourceItems.removeAll(filesToDelete);
            renderPhotos();
            if(sourceItems.isEmpty()) {
                viewModel.setUpdatePending(true);
            }
            showDeleteFeedback(getString(R.string.multiple_deleted_success, numOfFiles, totalFileSize));
        } else {
            if (vibration != null) vibration.reject();
            showDeleteFeedback(getString(R.string.gallery_delete_failed));
        }
    }
}
