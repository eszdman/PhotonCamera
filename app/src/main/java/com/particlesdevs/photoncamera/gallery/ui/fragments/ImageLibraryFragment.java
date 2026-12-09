package com.particlesdevs.photoncamera.gallery.ui.fragments;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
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
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;
import androidx.lifecycle.ViewModelProvider;
import androidx.navigation.NavController;
import androidx.navigation.NavDestination;
import androidx.navigation.Navigation;
import androidx.navigation.fragment.NavHostFragment;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.snackbar.Snackbar;
import com.particlesdevs.photoncamera.R;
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
import com.particlesdevs.photoncamera.gallery.viewmodel.GalleryViewModel;
import com.particlesdevs.photoncamera.ui.widget.FabPressSpring;
import com.particlesdevs.photoncamera.util.SystemBarsHelper;

import org.apache.commons.io.FileUtils;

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
    private boolean isFABOpen;
    private List<GalleryItem> galleryItems;
    private GalleryViewModel viewModel;
    private GalleryRawReprocessor rawReprocessor;
    private List<GalleryItem> sourceItems = new ArrayList<>();
    private int columns = 5;
    private boolean newestFirst = true;
    private String searchQuery = "";
    private String albumTitle;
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
        // M3E spring press-scale for the action FABs.
        FabPressSpring.attach(fragmentGalleryImageLibraryBinding.shareFab);
        FabPressSpring.attach(fragmentGalleryImageLibraryBinding.deleteFab);
        FabPressSpring.attach(fragmentGalleryImageLibraryBinding.numberFab);
        FabPressSpring.attach(fragmentGalleryImageLibraryBinding.compareFab);
        FabPressSpring.attach(fragmentGalleryImageLibraryBinding.reprocessRawFab);
        FabPressSpring.attach(fragmentGalleryImageLibraryBinding.settingsFab);
        viewModel = new ViewModelProvider(requireActivity()).get(GalleryViewModel.class);
        rawReprocessor = new ViewModelProvider(requireActivity()).get(GalleryRawReprocessor.class);
        rawReprocessor.getState().observe(getViewLifecycleOwner(), state -> updateRawBatchAction());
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
            viewModel.fetchAllMedia();
            viewModel.setCurrentFolderImages(viewModel.getAllSelectedImageFolder().getValue());
            viewModel.setUpdatePending(false);
        }
    }

    private void initImageAdapter(List<GalleryItem> items) {
        if (items == null) return;
        sourceItems = items;
        renderPhotos();
    }

    private void renderPhotos() {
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
        prepareTileTransition();
    }

    private void showAlbums() {
        List<GalleryItem> folders = viewModel.getSelectedDisplayFolders().getValue();
        if (folders == null || folders.isEmpty()) return;
        String[] names = folders.stream().map(GalleryItem::getDisplayName).toArray(String[]::new);
        BlurSupport.show(new MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.gallery_albums)
                .setItems(names, (dialog, which) -> {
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
        fragmentGalleryImageLibraryBinding.numberFab.setOnLongClickListener(v -> {
            onImageSelectionStopped();
            return true;
        });
        fragmentGalleryImageLibraryBinding.setOnNumFabClicked(this::onNumFabClicked);
        fragmentGalleryImageLibraryBinding.setOnShareFabClicked(this::onShareFabClicked);
        fragmentGalleryImageLibraryBinding.setOnDeleteFabClicked(this::onDeleteFabClicked);
        fragmentGalleryImageLibraryBinding.setOnCompareFabClicked(this::onCompareFabClicked);
        fragmentGalleryImageLibraryBinding.reprocessRawFab.setOnClickListener(this::onReprocessRawFabClicked);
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
        View action = fragmentGalleryImageLibraryBinding.reprocessRawFab;
        action.setVisibility(rawCount > 0 ? View.VISIBLE : View.GONE);
        // Compare remains INVISIBLE to reserve its bottom-row anchor. Reuse that
        // position unless both actions are visible, in which case stack RAW above it.
        boolean compareVisible = fragmentGalleryImageLibraryBinding.getCompareVisible();
        androidx.constraintlayout.widget.ConstraintLayout.LayoutParams params =
                (androidx.constraintlayout.widget.ConstraintLayout.LayoutParams) action.getLayoutParams();
        int bottomToTop = compareVisible ? R.id.compare_fab : -1;
        int bottomToBottom = compareVisible ? -1 : R.id.compare_fab;
        int margin = compareVisible ? Math.round(12 * getResources().getDisplayMetrics().density) : 0;
        if (params.bottomToTop != bottomToTop || params.bottomToBottom != bottomToBottom
                || params.bottomMargin != margin) {
            params.bottomToTop = bottomToTop;
            params.bottomToBottom = bottomToBottom;
            params.bottomMargin = margin;
            action.setLayoutParams(params);
        }
        boolean enabled = rawCount > 0 && rawReprocessor != null && !rawReprocessor.isRunning();
        action.setEnabled(enabled);
        action.setAlpha(enabled ? 1f : 0.38f);
        String label = getResources().getQuantityString(
                R.plurals.gallery_reprocess_selected_raw, rawCount, rawCount);
        action.setContentDescription(label);
        TooltipCompat.setTooltipText(action, label);
    }

    private void onReprocessRawFabClicked(View view) {
        if (rawReprocessor == null || rawReprocessor.isRunning()) return;
        List<MediaFile> rawFiles = getSelectedRawFiles();
        if (!rawFiles.isEmpty() && rawReprocessor.start(rawFiles)) {
            onImageSelectionStopped();
        }
        updateRawBatchAction();
    }

    private void onCompareFabClicked(View view) {
        if (imageGridAdapter.getSelectedItems().stream().anyMatch(item -> item.getFile().isZip())) return;
        List<GalleryItem> selectedItems = imageGridAdapter.getSelectedItems();
        if (selectedItems.size() == 2) {
            NavController navController = Navigation.findNavController(view);
            Bundle b = new Bundle(2);
            int image1pos = sourceItems.indexOf(selectedItems.get(0));
            int image2pos = sourceItems.indexOf(selectedItems.get(1));
            b.putInt(Constants.IMAGE1_KEY, image1pos);
            b.putInt(Constants.IMAGE2_KEY, image2pos);
            navController.navigate(R.id.action_imageLibraryFragment_to_imageCompareFragment, b);
        }
    }

    private void onDeleteFabClicked(View view) {
        List<GalleryItem> filesToDelete = imageGridAdapter.getSelectedItems();
        String numOfFiles = String.valueOf(filesToDelete.size());
        String totalFileSize = FileUtils.byteCountToDisplaySize((int) filesToDelete.stream().mapToLong(value -> value.getFile().getSize()).sum());
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(getContext());
        BlurSupport.show(builder
                .setMessage(getContext().getString(R.string.sure_delete_multiple, numOfFiles, totalFileSize))
                .setTitle(android.R.string.dialog_alert_title)
                .setIcon(R.drawable.ic_delete)
                .setNegativeButton(R.string.cancel, (dialog, which) -> dialog.dismiss())
                .setPositiveButton(R.string.yes, (dialog, which) -> GalleryFileOperations.deleteImageFiles(getActivity(), filesToDelete.stream().map(galleryItem -> (ImageFile) galleryItem.getFile()).collect(Collectors.toList()), this::handleImagesDeletedCallback))
                .create());
    }

    private void onShareFabClicked(View view) {
        Intent shareIntent = GalleryShare.createIntent(imageGridAdapter.getSelectedItems().stream()
                .map(GalleryItem::getFile).collect(Collectors.toList()));
        startActivity(Intent.createChooser(shareIntent, null));
    }

    private void onNumFabClicked(View view) {
        if (!isFABOpen) {
            showFABMenu();
        } else {
            closeFABMenu();
        }
    }

    private void onSettingsFabClicked(View view) {
        NavController navController = Navigation.findNavController(view);
        navController.navigate(R.id.action_imageLibraryFragment_to_gallerySettingsFragment);
        if (imageGridAdapter != null) imageGridAdapter.deselectAll();
    }

    private void showFABMenu() {
        isFABOpen = true;
        fragmentGalleryImageLibraryBinding.deleteFab.animate()
                .translationY(-getResources().getDimension(R.dimen.standard_65))
                .setDuration(Motion.durationShort4(requireContext()))
                .setInterpolator(Motion.emphasized(requireContext())).start();
        fragmentGalleryImageLibraryBinding.shareFab.animate()
                .translationY(-getResources().getDimension(R.dimen.standard_125))
                .setDuration(Motion.durationShort4(requireContext()))
                .setInterpolator(Motion.emphasized(requireContext())).start();
    }

    private void closeFABMenu() {
        isFABOpen = false;
        fragmentGalleryImageLibraryBinding.deleteFab.animate().translationY(0)
                .setDuration(Motion.durationShort4(requireContext()))
                .setInterpolator(Motion.emphasizedDecelerate(requireContext())).start();
        fragmentGalleryImageLibraryBinding.shareFab.animate().translationY(0)
                .setDuration(Motion.durationShort4(requireContext()))
                .setInterpolator(Motion.emphasizedDecelerate(requireContext())).start();
    }

    @Override
    public void onItemClicked(int position, View view, GalleryItem galleryItem) {
        if (navController.getCurrentDestination() == null
                || navController.getCurrentDestination().getId() != R.id.imageLibraryFragment) return;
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

    @Override
    public void onImageSelectionChanged(int numOfSelectedFiles) {
        fragmentGalleryImageLibraryBinding.setButtonsVisible(true);
        fragmentGalleryImageLibraryBinding.setSelectedCount(String.valueOf(numOfSelectedFiles));
        fragmentGalleryImageLibraryBinding.setCompareVisible(numOfSelectedFiles == 2
                && imageGridAdapter.getSelectedItems().stream().noneMatch(item -> item.getFile().isZip()));
        updateRawBatchAction();
    }

    @Override
    public void onImageSelectionStopped() {
        if (imageGridAdapter != null) {
            imageGridAdapter.deselectAll();
            if (isFABOpen) {
                closeFABMenu();
            }
            if (fragmentGalleryImageLibraryBinding != null) {
                fragmentGalleryImageLibraryBinding.setButtonsVisible(false);
                updateRawBatchAction();
            }
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (isFABOpen) {
            closeFABMenu();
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
        recyclerView.setAdapter(null);
        imageGridAdapter = null;
        fragmentGalleryImageLibraryBinding = null;
        super.onDestroyView();
    }

    public void handleImagesDeletedCallback(boolean isDeleted) {
        if (isDeleted) {
            List<GalleryItem> filesToDelete = imageGridAdapter.getSelectedItems();

            String numOfFiles = String.valueOf(filesToDelete.size());
            String totalFileSize = FileUtils.byteCountToDisplaySize((int) filesToDelete.stream().mapToLong(value -> value.getFile().getSize()).sum());
            sourceItems.removeAll(filesToDelete);
            renderPhotos();
            if(sourceItems.isEmpty()) {
                viewModel.setUpdatePending(true);
            }
            Snackbar.make(getView(),
                    getString(R.string.multiple_deleted_success, numOfFiles, totalFileSize),
                    Snackbar.LENGTH_SHORT).show();
        } else {
            Snackbar.make(getView(),
                    "Deletion Failed!",
                    Snackbar.LENGTH_SHORT).show();
        }
    }
}
