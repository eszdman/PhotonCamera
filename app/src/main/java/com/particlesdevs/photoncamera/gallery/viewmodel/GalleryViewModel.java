package com.particlesdevs.photoncamera.gallery.viewmodel;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.particlesdevs.photoncamera.gallery.files.GalleryFileOperations;
import com.particlesdevs.photoncamera.util.Log;
import com.particlesdevs.photoncamera.gallery.model.GalleryItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Comparator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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

    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean initialLoadStarted;
    private int generation;

    public void loadInitialMedia() {
        if (initialLoadStarted) return;
        initialLoadStarted = true;
        int request = ++generation;
        loader.execute(() -> {
            List<GalleryItem> folders;
            try {
                folders = readFolders();
            } catch (RuntimeException e) {
                Log.e("GalleryViewModel", "Cannot load gallery folders", e);
                folders = new ArrayList<>();
            }
            List<GalleryItem> result = folders;
            main.post(() -> {
                if (request != generation) return;
                publishFolders(result);
                setCurrentFolderImages(allSelectedImagesFolder.getValue());
            });
        });
    }

    public void fetchAllMedia() {
        generation++;
        publishFolders(readFolders());
    }

    /** Reload after the media scan without doing disk/provider work on the UI thread. */
    public void refreshAfterReprocessing() {
        int request = ++generation;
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
        loader.execute(() -> {
            try {
                List<GalleryItem> folders = readFolders();
                main.post(() -> {
                    if (request != generation) return;
                    publishFolders(folders);
                    GalleryItem selected = allSelectedImagesFolder.getValue();
                    for (GalleryItem folder : folders) {
                        if (folder.getDisplayName().equals(folderName)) { selected = folder; break; }
                    }
                    setCurrentFolderImages(selected);
                });
            } catch (RuntimeException e) {
                Log.e("GalleryViewModel", "Cannot refresh reprocessed image", e);
            }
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
        generation++;
        loader.shutdownNow();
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
}
