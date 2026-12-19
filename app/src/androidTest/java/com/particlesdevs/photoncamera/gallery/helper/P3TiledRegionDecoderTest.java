package com.particlesdevs.photoncamera.gallery.helper;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.net.Uri;

import androidx.exifinterface.media.ExifInterface;
import androidx.test.core.app.ApplicationProvider;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class P3TiledRegionDecoderTest {
    @Test public void sampledAndZoomedTilesStayInFileCoordinatesDespiteExif() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        File file = File.createTempFile("tile-orientation", ".jpg", context.getCacheDir());
        try {
            writeQuadrants(file);
            for (int orientation : new int[]{ExifInterface.ORIENTATION_ROTATE_90,
                    ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_ROTATE_180,
                    ExifInterface.ORIENTATION_NORMAL}) {
                ExifInterface exif = new ExifInterface(file);
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, Integer.toString(orientation));
                exif.saveAttributes();
                P3TiledRegionDecoder decoder = new P3TiledRegionDecoder(false);
                try {
                    assertEquals(new Point(192, 128), decoder.init(context, Uri.fromFile(file)));
                    // The first tile also fits a rotated 128x192 image; the other does not.
                    // Previously only the latter would fall back to unrotated pixels at zoom.
                    for (int sample : new int[]{2, 1}) {
                        assertTile(decoder, new Rect(16, 16, 64, 48), sample, Color.RED);
                        assertTile(decoder, new Rect(128, 80, 176, 112), sample, Color.YELLOW);
                    }
                } finally {
                    decoder.recycle();
                }
            }
        } finally {
            file.delete();
        }
    }

    private static void writeQuadrants(File file) throws Exception {
        Bitmap bitmap = Bitmap.createBitmap(192, 128, Bitmap.Config.ARGB_8888, false,
                ColorSpace.get(ColorSpace.Named.DISPLAY_P3));
        try (FileOutputStream stream = new FileOutputStream(file)) {
            Canvas canvas = new Canvas(bitmap);
            Paint paint = new Paint();
            int[] colors = {Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW};
            for (int i = 0; i < colors.length; i++) {
                int x = (i % 2) * 96, y = (i / 2) * 64;
                paint.setColor(colors[i]);
                canvas.drawRect(x, y, x + 96, y + 64, paint);
            }
            assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 98, stream));
        } finally {
            bitmap.recycle();
        }
    }

    private static void assertTile(P3TiledRegionDecoder decoder, Rect rect, int sample, int expected) {
        Bitmap tile = decoder.decodeRegion(rect, sample);
        assertNotNull(tile);
        try {
            assertEquals(rect.width() / sample, tile.getWidth());
            assertEquals(rect.height() / sample, tile.getHeight());
            assertEquals(ColorSpace.get(ColorSpace.Named.DISPLAY_P3), tile.getColorSpace());
            int pixel = tile.getPixel(tile.getWidth() / 2, tile.getHeight() / 2);
            // Allow JPEG quantization and conversion from Display P3 back to sRGB.
            assertEquals(Color.red(expected), Color.red(pixel), 24);
            assertEquals(Color.green(expected), Color.green(pixel), 24);
            assertEquals(Color.blue(expected), Color.blue(pixel), 24);
        } finally {
            tile.recycle();
        }
    }
}
