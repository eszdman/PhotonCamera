package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.graphics.BitmapFactory;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunablePngPreference;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.MockedStatic;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class LutBackupTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void selectedPngRoundTripsWithoutOverwritingDifferentLocalLut() throws Exception {
        Context context = mock(Context.class);
        when(context.getFilesDir()).thenReturn(temporary.newFolder());
        File dir = TunablePngPreference.getPngsDir(context);
        assertTrue(dir.mkdirs());
        File original = new File(dir, "film.png");
        byte[] expected = new byte[128 * 1024 + 1]; // Multiple full chunks and a remainder.
        new Random(123).nextBytes(expected);
        Files.write(original.toPath(), expected);
        Map<String, Object> tunables = new LinkedHashMap<>();
        tunables.put("Initial.postlut", original.getName());
        tunables.put("Initial.toneMix", 0.3);
        LutBackup.embed(context, tunables);
        assertArrayEquals(new String[]{"Initial.toneMix", "Initial.postlut", "Initial.postlut.png_base64_chunks"},
                tunables.keySet().toArray());
        String json = new GsonBuilder().setPrettyPrinting().create().toJson(tunables);
        for (String line : json.split("\n")) assertTrue(line.length() < 140);
        JsonArray legacy = new JsonArray();
        for (int start = 0; start < expected.length; start += 49152) {
            byte[] chunk = java.util.Arrays.copyOfRange(expected, start, Math.min(start + 49152, expected.length));
            legacy.add(java.util.Base64.getEncoder().encodeToString(chunk));
        }
        Files.write(original.toPath(), new byte[]{1, 2});
        try (MockedStatic<BitmapFactory> factory = mockStatic(BitmapFactory.class)) {
            factory.when(() -> BitmapFactory.decodeFile(anyString(), any())).thenAnswer(call -> {
                BitmapFactory.Options bounds = call.getArgument(1);
                bounds.outWidth = 512;
                bounds.outHeight = 512;
                bounds.outMimeType = "image/png";
                return null;
            });
            for (int i = 0; i < 2; i++) {
                JsonObject settings = JsonParser.parseString(json).getAsJsonObject();
                if (i == 1) settings.add("Initial.postlut.png_base64_chunks", legacy);
                LutBackup.restore(context, settings);
                assertEquals("film_1.png", settings.get("Initial.postlut").getAsString());
                assertEquals(2, settings.size());
                assertArrayEquals(expected, Files.readAllBytes(new File(dir, "film_1.png").toPath()));
                assertArrayEquals(new byte[]{1, 2}, Files.readAllBytes(original.toPath()));
            }
        }
    }

    @Test public void acceptsLegacyNameAndRejectsPathTraversal() throws Exception {
        Context context = mock(Context.class);
        when(context.getString(R.string.settings_lut_invalid_name)).thenReturn("Недопустимое имя файла LUT");
        JsonObject settings = new JsonObject();
        settings.addProperty("Initial.postlut", "film.png");
        LutBackup.restore(context, settings);
        assertEquals("film.png", settings.get("Initial.postlut").getAsString());
        settings.addProperty("Initial.postlut", "../film.png");
        IOException error = assertThrows(IOException.class, () -> LutBackup.restore(context, settings));
        assertEquals("Недопустимое имя файла LUT", error.getMessage());
    }
}
