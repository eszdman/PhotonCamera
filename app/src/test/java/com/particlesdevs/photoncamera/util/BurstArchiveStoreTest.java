package com.particlesdevs.photoncamera.util;

import android.content.Context;
import android.net.Uri;

import androidx.documentfile.provider.DocumentFile;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class BurstArchiveStoreTest {
    @Test public void primaryStorageUsesOnlyEightRecentNamesAndNoDirectoryQuery() throws Exception {
        Context context = mock(Context.class);
        Uri folder = mock(Uri.class);
        when(folder.getAuthority()).thenReturn("com.android.externalstorage.documents");
        DocumentFile pending = mock(DocumentFile.class);
        when(pending.renameTo(anyString())).thenReturn(true);
        BurstArchiveStore.renameArchive(context, folder, pending, "shot", ".craw");
        BurstArchiveStore.renameArchive(context, folder, pending, "shot", ".zip");
        BurstArchiveStore.renameArchive(context, folder, pending, "shot", ".craw");
        verify(pending).renameTo("shot.zip");
        verify(pending).renameTo("shot_1.craw");
        for (int i = 0; i < 8; i++)
            BurstArchiveStore.renameArchive(context, folder, pending, "next" + i, ".craw");
        BurstArchiveStore.renameArchive(context, folder, pending, "shot", ".craw");
        verify(pending, times(2)).renameTo("shot.craw");
        verifyNoInteractions(context);
    }

    @Test public void failedPublicationDoesNotConsumeName() throws Exception {
        Uri folder = mock(Uri.class);
        when(folder.getAuthority()).thenReturn("com.android.externalstorage.documents");
        DocumentFile pending = mock(DocumentFile.class);
        when(pending.renameTo("retry.craw")).thenReturn(false, true);
        assertThrows(IOException.class, () ->
                BurstArchiveStore.renameArchive(null, folder, pending, "retry", ".craw"));
        BurstArchiveStore.renameArchive(null, folder, pending, "retry", ".craw");
        verify(pending, times(2)).renameTo("retry.craw");
    }

    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void localStorageSkipsPreexistingFiles() throws Exception {
        Path dir = temporary.getRoot().toPath();
        Files.createFile(dir.resolve("older.craw"));
        Uri folder = mock(Uri.class);
        when(folder.getScheme()).thenReturn("file");
        when(folder.getPath()).thenReturn(dir.toString());
        DocumentFile pending = mock(DocumentFile.class);
        when(pending.renameTo("older_1.craw")).thenReturn(true);
        BurstArchiveStore.renameArchive(null, folder, pending, "older", ".craw");
        verify(pending).renameTo("older_1.craw");
    }
}
