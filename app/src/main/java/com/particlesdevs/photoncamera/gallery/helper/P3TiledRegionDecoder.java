package com.particlesdevs.photoncamera.gallery.helper;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.ColorSpace;
import android.graphics.Point;
import android.graphics.Rect;
import android.net.Uri;

import com.davemorrissey.labs.subscaleview.decoder.ImageRegionDecoder;

import java.io.IOException;
import java.io.InputStream;

/**
 * SSIV requests rectangles in stored file coordinates and applies EXIF when drawing.
 * Both sampled and native tiles must be unrotated. ImageDecoder auto-orients its
 * output and crops in scaled output coordinates, unlike BitmapRegionDecoder.
 */
public class P3TiledRegionDecoder implements ImageRegionDecoder {

    private Context context;
    private Uri uri;
    private Point dimensions;
    private BitmapRegionDecoder regions;
    private ColorSpace colorSpace;
    private final boolean useHardware;

    public P3TiledRegionDecoder() {
        this(true);
    }

    public P3TiledRegionDecoder(boolean useHardware) {
        this.useHardware = useHardware;
    }

    @Override
    public Point init(Context context, Uri uri) throws Exception {
        this.context = context.getApplicationContext();
        this.uri = uri;
        try (InputStream is = context.getContentResolver().openInputStream(uri)) {
            if (is == null) throw new IOException("openInputStream null");
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(is, null, opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0) throw new IOException("invalid bounds");
            dimensions = new Point(opts.outWidth, opts.outHeight);
            // Request the embedded profile explicitly instead of defaulting P3 tiles to sRGB.
            colorSpace = opts.outColorSpace;
        }
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input != null) regions = BitmapRegionDecoder.newInstance(input, false);
        } catch (IOException unsupported) {
            // Some codecs support BitmapFactory but not region decoding.
            regions = null;
        }
        return dimensions;
    }

    @Override
    public Bitmap decodeRegion(Rect sRect, int sampleSize) {
        if (regions != null) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sampleSize;
            opts.inPreferredConfig = useHardware ? Bitmap.Config.HARDWARE : Bitmap.Config.ARGB_8888;
            opts.inPreferredColorSpace = colorSpace;
            try {
                Bitmap tile = regions.decodeRegion(sRect, opts);
                if (tile != null) return tile;
            } catch (IllegalArgumentException unsupported) {
                // Older platforms can reject a source profile as a preferred color space.
            }
        }
        return fallbackDecode(sRect, sampleSize);
    }

    private Bitmap fallbackDecode(Rect sRect, int sampleSize) {
        try (InputStream is = context.getContentResolver().openInputStream(uri)) {
            if (is == null) return null;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sampleSize;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap full = BitmapFactory.decodeStream(is, null, opts);
            if (full == null) return null;
            // Crop to sRect scaled by sampleSize.
            int sample = Math.max(1, sampleSize);
            int left = sRect.left / sample;
            int top = sRect.top / sample;
            int w = sRect.width() / sample;
            int h = sRect.height() / sample;
            left = Math.max(0, Math.min(left, full.getWidth() - 1));
            top = Math.max(0, Math.min(top, full.getHeight() - 1));
            w = Math.min(w, full.getWidth() - left);
            h = Math.min(h, full.getHeight() - top);
            if (w <= 0 || h <= 0) return full;
            Bitmap cropped = Bitmap.createBitmap(full, left, top, w, h);
            if (cropped != full) full.recycle();
            return cropped;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public boolean isReady() {
        return dimensions != null && uri != null;
    }

    @Override
    public void recycle() {
        dimensions = null;
        uri = null;
        context = null;
        if (regions != null) regions.recycle();
        regions = null;
        colorSpace = null;
    }
}
