package com.particlesdevs.photoncamera.settings;

import android.content.Context;
import android.graphics.BitmapFactory;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.ui.settings.custompreferences.TunablePngPreference;

import org.apache.commons.io.FileUtils;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;

/** Keep the existing filename setting readable by old builds, alongside the selected PNG. */
final class LutBackup {
    private static final String NAME = "Initial.postlut";
    private static final String DATA = "Initial.postlut.png_base64_chunks";
    // Pretty-printed JSON puts each array entry on its own line (120 Base64 characters).
    private static final int CHUNK_BYTES = 90;
    private static final int MAX_ENCODED_CHUNK = 64 * 1024; // Also read older 48 KiB chunks.
    private static final int MAX_BYTES = 96 * 1024 * 1024;

    private static void validateName(Context context, String name) throws IOException {
        if (!name.toLowerCase(Locale.ROOT).endsWith(".png") || name.contains("/")
                || name.contains("\\") || name.indexOf('\0') >= 0) {
            throw new IOException(context.getString(R.string.settings_lut_invalid_name));
        }
    }

    static void embed(Context context, Map<String, Object> tunables) throws IOException {
        String name = (String) tunables.get(NAME);
        if (name == null || name.isEmpty()) return;
        validateName(context, name);
        File file = new File(TunablePngPreference.getPngsDir(context), name);
        if (file.length() > MAX_BYTES) throw new IOException(context.getString(R.string.settings_lut_too_large));
        // Bound temporary allocations for 4096x4096 LUTs, including Gson's string escaping.
        JsonArray chunks = new JsonArray();
        byte[] buffer = new byte[CHUNK_BYTES];
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(file))) {
            int count;
            while ((count = in.read(buffer)) != -1) {
                chunks.add(Base64.getEncoder().encodeToString(count == buffer.length
                        ? buffer : Arrays.copyOf(buffer, count)));
            }
        }
        // Reinsert the filename immediately before its payload in the ordered export.
        tunables.remove(NAME);
        tunables.put(NAME, name);
        tunables.put(DATA, chunks);
    }

    static void restore(Context context, JsonObject tunables) throws IOException {
        if (!tunables.has(NAME) && !tunables.has(DATA)) return;
        if (!tunables.has(NAME)) throw new IOException(context.getString(R.string.settings_lut_missing_name));
        String name = tunables.get(NAME).getAsString();
        validateName(context, name);
        if (!tunables.has(DATA)) return; // Legacy filename-only backup.
        JsonArray chunks = tunables.remove(DATA).getAsJsonArray();
        File dir = TunablePngPreference.getPngsDir(context);
        Files.createDirectories(dir.toPath());
        File temp = File.createTempFile("lut-", ".tmp", dir);
        try {
            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(temp))) {
                int total = 0;
                for (JsonElement chunk : chunks) {
                    String text = chunk.getAsString();
                    if (text.length() > MAX_ENCODED_CHUNK) throw new IOException(context.getString(R.string.settings_lut_invalid_chunk));
                    byte[] data = Base64.getDecoder().decode(text);
                    total += data.length;
                    if (total > MAX_BYTES) throw new IOException(context.getString(R.string.settings_lut_too_large));
                    out.write(data);
                }
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(temp.getPath(), bounds);
            if (!"image/png".equals(bounds.outMimeType) || bounds.outHeight != bounds.outWidth
                    || !Arrays.asList(512, 1000, 1728, 2744, 4096).contains(bounds.outWidth)) {
                throw new IOException(context.getString(R.string.settings_lut_invalid_png));
            }
            File dest = new File(dir, name);
            String stem = name.substring(0, name.length() - 4);
            for (int i = 1; dest.exists() && !FileUtils.contentEquals(temp, dest); i++) {
                dest = new File(dir, stem + "_" + i + ".png");
            }
            if (!dest.exists()) Files.move(temp.toPath(), dest.toPath());
            tunables.addProperty(NAME, dest.getName());
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }
}
