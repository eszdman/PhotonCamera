package com.particlesdevs.photoncamera.gallery.ui.fragments;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.ViewModelProvider;
import androidx.preference.MultiSelectListPreference;
import androidx.preference.PreferenceFragmentCompat;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.files.GalleryFileOperations;
import com.particlesdevs.photoncamera.gallery.viewmodel.GalleryViewModel;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

public class GallerySettingsFragment extends PreferenceFragmentCompat {
    private GalleryViewModel viewModel;

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        setPreferencesFromResource(R.xml.gallery_preferences, rootKey);
        viewModel = new ViewModelProvider(requireActivity()).get(GalleryViewModel.class);
    }

    @NonNull
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        final MultiSelectListPreference foldersList = findPreference(getString(R.string.pref_folders_list));
        if (foldersList != null) {
            // Enumerating MediaStore is expensive: load the folder list off the
            // main thread and populate the picker once it arrives.
            viewModel.loadAllFolders(folders -> {
                if (folders == null || !isAdded()) return;
                foldersList.setEntries(folders.stream().map(GalleryFileOperations.ImagesFolder::getFolderName).toArray(String[]::new));
                foldersList.setEntryValues(folders.stream().map(f -> String.valueOf(f.getFolderId())).toArray(String[]::new));
                foldersList.setOnPreferenceChangeListener((preference, newValue) -> {
                    foldersList.setSummary(updateValuesAndGetSummaryText(foldersList, (Set<?>) newValue));
                    viewModel.setUpdatePending(true);
                    return true;
                });
                foldersList.setSummary(updateValuesAndGetSummaryText(foldersList, foldersList.getValues()));
            });
        }
        return super.onCreateView(inflater, container, savedInstanceState);
    }

    private String updateValuesAndGetSummaryText(MultiSelectListPreference pref, Set<?> values) {
        CharSequence[] ids = pref.getEntryValues();
        CharSequence[] names = pref.getEntries();
        ArrayList<String> selectedNames = new ArrayList<>();
        Set<String> selectedIds = new HashSet<>();
        for (int i = 0; i < ids.length; i++) {
            // Match the picker strings directly; stale or malformed IDs need not be parsed.
            String id = ids[i].toString();
            if (values.contains(id)) {
                selectedIds.add(id);
                selectedNames.add(names[i].toString());
            }
        }
        if (!selectedIds.equals(values)) {
            pref.setValues(selectedIds);
            viewModel.setUpdatePending(true);
        }
        selectedNames.sort(String::compareTo);
        return String.join(", ", selectedNames);
    }
}
