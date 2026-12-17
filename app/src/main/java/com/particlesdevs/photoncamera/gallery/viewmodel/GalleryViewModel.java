package com.particlesdevs.photoncamera.gallery.viewmodel;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.particlesdevs.photoncamera.gallery.files.GalleryFileOperations;
import com.particlesdevs.photoncamera.gallery.helper.GalleryExecutors;
import com.particlesdevs.photoncamera.util.Log;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Comparator;
import java.util.function.Consumer;

public class GalleryViewModel extends AndroidViewModel {
    private final MutableLiveData<GalleryItem> allSelectedImagesFolder = new MutableLiveData<>(GalleryItem.createEmpty());
    private final MutableLiveData<List<GalleryItem>> selectedDisplayFolders = new MutableLiveData<>(new ArrayList<>(0));

    private final MutableLiveData<List<GalleryItem>> currentFolderImages = new MutableLiveData<>();
    // Identity, rather than adapter position, survives sorting and date-header insertion.
    private Long transitionImageId;

    public Long getTransitionImageId() { return transitionImageId; }
    public void setTransitionImageId(Long id) { transitionImageId = id; }
    private final MutableLiveData<Boolean> updatePendingLiveData=new MutableLiveData<>(false);


    public MutableLiveData<Boolean> getUpdatePending() {
        return updatePendingLiveData;
    }

    public void setUpdatePending(boolean updatePending) {
        updatePendingLiveData.setValue(updatePending);
    }

    public GalleryViewModel(@NonNull Application application) {
        super(application);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean initialLoadStarted;
    /** Guards the fetch-in-flight state and the callback queue below. */
    private final Object fetchLock = new Object();
    private boolean fetchInFlight;
    private boolean fetchQueued;
    private final ArrayList<Runnable> fetchCallbacks = new ArrayList<>();

    public void loadInitialMedia() {
        if (initialLoadStarted) return;
        initialLoadStarted = true;
        fetchAllMedia(() -> setCurrentFolderImages(allSelectedImagesFolder.getValue()));
    }

    public void fetchAllMedia() {
        fetchAllMedia(null);
    }

    /**
     * Enumerates MediaStore on the shared gallery IO queue and publishes the
     * folder lists on the main thread.
     *
     * <p>Requests are coalesced: while one scan is running any further request
     * queues a single rerun, because the running scan may have started before
     * the change that triggered the request.
     *
     * @param onFetched optional callback invoked on the main thread after the
     *                  lists were published
     */
    public void fetchAllMedia(@Nullable Runnable onFetched) {
        synchronized (fetchLock) {
            if (onFetched != null) {
                fetchCallbacks.add(onFetched);
            }
            if (fetchInFlight) {
                fetchQueued = true;
                return;
            }
            fetchInFlight = true;
        }
        GalleryExecutors.io().execute(this::enumerateAndPublish);
    }

    private void enumerateAndPublish() {
        List<GalleryItem> result = null;
        try {
            result = readFolders();
        } catch (RuntimeException e) {
            Log.e("GalleryViewModel", "Cannot load gallery folders", e);
        }
        final List<GalleryItem> fetched = result;
        main.post(() -> {
            if (fetched != null) {
                publishFolders(fetched);
            }
            List<Runnable> callbacks;
            boolean rerun;
            synchronized (fetchLock) {
                callbacks = new ArrayList<>(fetchCallbacks);
                fetchCallbacks.clear();
                rerun = fetchQueued;
                fetchQueued = false;
                if (!rerun) {
                    fetchInFlight = false;
                }
            }
            for (Runnable callback : callbacks) {
                try {
                    callback.run();
                } catch (Throwable t) {
                    Log.d("GalleryViewModel", "Media fetch callback failed " + Log.getStackTraceString(t));
                }
            }
            if (rerun) {
                GalleryExecutors.io().execute(this::enumerateAndPublish);
            }
        });
    }

    /** Reload after the media scan without doing disk/provider work on the UI thread. */
    public void refreshAfterReprocessing() {
        String selectedName = null;
        List<GalleryItem> oldFolders = selectedDisplayFolders.getValue();
        if (oldFolders != null) {
            for (GalleryItem folder : oldFolders) {
                if (folder.getFiles() == currentFolderImages.getValue()) {
                    selectedName = folder.getDisplayName();
                    break;
                }
            }
        }
        final String folderName = selectedName;
        fetchAllMedia(() -> {
            GalleryItem selected = allSelectedImagesFolder.getValue();
            List<GalleryItem> folders = selectedDisplayFolders.getValue();
            if (folders != null) {
                for (GalleryItem folder : folders) {
                    if (folder.getDisplayName().equals(folderName)) { selected = folder; break; }
                }
            }
            setCurrentFolderImages(selected);
        });
    }

    private List<GalleryItem> readFolders() {
        List<GalleryItem> folders = new ArrayList<>();
        List<GalleryItem> images = new ArrayList<>();
        for (GalleryFileOperations.ImagesFolder source :
                GalleryFileOperations.fetchSelectedFolders(getApplication().getContentResolver())) {
            GalleryItem folder = new GalleryItem(source.getTopImage());
            folder.setDisplayName(source.getFolderName());
            source.getAllImageFiles().forEach(file -> folder.getFiles().add(new GalleryItem(file)));
            images.addAll(folder.getFiles());
            folders.add(folder);
        }
        if (!images.isEmpty()) {
            images.sort(Comparator.comparingLong((GalleryItem item) -> item.getFile().getLastModified()).reversed());
            GalleryItem all = new GalleryItem(images.get(0).getFile());
            all.setDisplayName("ALL");
            // Selection in an individual folder is independent of selection in ALL.
            images.forEach(item -> all.getFiles().add(new GalleryItem(item.getFile())));
            folders.add(0, all);
        }
        return folders;
    }

    private void publishFolders(List<GalleryItem> folders) {
        allSelectedImagesFolder.setValue(folders.isEmpty() ? GalleryItem.createEmpty() : folders.get(0));
        selectedDisplayFolders.setValue(folders);
    }

    @Override
    protected void onCleared() {
        synchronized (fetchLock) {
            fetchCallbacks.clear();
            fetchQueued = false;
        }
    }

    public LiveData<GalleryItem> getAllSelectedImageFolder() {
        return allSelectedImagesFolder;
    }

    public MutableLiveData<List<GalleryItem>> getCurrentFolderImages() {
        return currentFolderImages;
    }

    public void setCurrentFolderImages(GalleryItem currentFolder) {
        currentFolderImages.setValue(currentFolder.getFiles());
    }

    public MutableLiveData<List<GalleryItem>> getSelectedDisplayFolders() {
        return selectedDisplayFolders;
    }

    /** Enumerates every MediaStore folder off the main thread for the picker. */
    public void loadAllFolders(Consumer<ArrayList<GalleryFileOperations.ImagesFolder>> onLoaded) {
        GalleryExecutors.io().execute(() -> {
            ArrayList<GalleryFileOperations.ImagesFolder> folders = null;
            try {
                folders = new ArrayList<>(GalleryFileOperations.FindAllFoldersWithImages(
                        getApplication().getContentResolver()));
            } catch (Throwable t) {
                Log.d("GalleryViewModel", "Folder scan failed " + Log.getStackTraceString(t));
            }
            final ArrayList<GalleryFileOperations.ImagesFolder> result = folders;
            main.post(() -> onLoaded.accept(result));
        });
    }
}
