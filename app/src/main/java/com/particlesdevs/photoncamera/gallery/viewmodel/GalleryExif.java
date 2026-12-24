package com.particlesdevs.photoncamera.gallery.viewmodel;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.BitmapFactory;
import android.graphics.Point;
import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.exifinterface.media.ExifInterface;

import com.particlesdevs.photoncamera.R;
import com.particlesdevs.photoncamera.gallery.helper.ExifDescriptionDecoder;
import com.particlesdevs.photoncamera.util.Log;
import com.particlesdevs.photoncamera.util.Utilities;

import java.io.InputStream;
import java.io.InterruptedIOException;
import java.text.NumberFormat;
import java.util.StringJoiner;

/** Photo metadata shared by the camera thumbnail, gallery caption and details panel. */
public final class GalleryExif {
    String make;
    String model;
    String width;
    String length;
    String date;
    String description;
    String exposureText;
    String apertureText;
    String focalText;
    String isoText;
    String megapixels;

    public String caption(String filename) {
        StringJoiner details = new StringJoiner(" | ");
        for (String value : new String[]{exposureText, isoText, apertureText, focalText, megapixels}) {
            if (value != null) details.add(value);
        }
        return details.length() == 0 ? filename : filename + "\n" + details;
    }

    /** Reads burst details without opening any image decoder. */
    @Nullable
    static GalleryExif readArchive(Resources resources, ContentResolver resolver, Uri uri, String displayName) {
        try (InputStream input = resolver.openInputStream(uri)) {
            if (input != null) return fromArchive(resources, BurstArchiveMetadata.read(input, displayName));
        } catch (InterruptedIOException cancelled) {
            return null;
        } catch (Exception e) {
            Log.d("GalleryExif", "Burst metadata unavailable: " + e.getMessage());
        }
        GalleryExif fallback = new GalleryExif();
        fallback.date = BurstArchiveMetadata.captureDate(null, displayName);
        return fallback;
    }

    private static GalleryExif fromArchive(Resources resources, BurstArchiveMetadata metadata) {
        GalleryExif data = new GalleryExif();
        data.make = metadata.make;
        data.model = metadata.model;
        data.date = metadata.date;
        data.description = metadata.description;
        if (metadata.width > 0 && metadata.height > 0) {
            data.width = Integer.toString(metadata.width);
            data.length = Integer.toString(metadata.height);
            data.megapixels = resources.getString(R.string.gallery_exif_megapixels,
                    (double) metadata.width * metadata.height / 1E6);
        }
        if (metadata.iso > 0) data.isoText = "ISO" + metadata.iso;
        data.setCaptureDetails(resources, metadata.exposure, metadata.aperture, metadata.focalLength);
        return data;
    }

    private void setCaptureDetails(Resources resources, double exposure, double aperture, double focalLength) {
        if (exposure > 0) {
            exposureText = resources.getString(R.string.gallery_exif_exposure, Utilities.formatExposureTime(exposure));
        }
        NumberFormat lensValue = NumberFormat.getNumberInstance(resources.getConfiguration().getLocales().get(0));
        lensValue.setGroupingUsed(false);
        lensValue.setMaximumFractionDigits(3);
        if (Double.isFinite(aperture) && aperture > 0) apertureText = "ƒ/" + lensValue.format(aperture);
        if (Double.isFinite(focalLength) && focalLength > 0) {
            focalText = resources.getString(R.string.gallery_exif_focal_length, lensValue.format(focalLength));
        }
    }

    /** Runs on the metadata worker. */
    @Nullable
    public static GalleryExif read(Context context, Uri uri, @Nullable Point knownDimensions) {
        return read(context.getResources(), context.getContentResolver(), uri, knownDimensions);
    }

    @Nullable
    static GalleryExif read(Resources resources, ContentResolver contentResolver, Uri uri,
                            @Nullable Point knownDimensions) {
        try (InputStream inputStream = contentResolver.openInputStream(uri)) {
            if (inputStream == null) return null;
            ExifInterface exifInterface = new ExifInterface(inputStream);
            GalleryExif data = new GalleryExif();
            data.make = exifInterface.getAttribute(ExifInterface.TAG_MAKE);
            data.model = exifInterface.getAttribute(ExifInterface.TAG_MODEL);
            data.width = exifInterface.getAttribute(ExifInterface.TAG_IMAGE_WIDTH);
            data.length = exifInterface.getAttribute(ExifInterface.TAG_IMAGE_LENGTH);
            String iso = exifInterface.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY);
            if (iso != null) data.isoText = "ISO" + iso;
            data.setCaptureDetails(resources, exifInterface.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0),
                    exifInterface.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0),
                    exifInterface.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0));
            data.date = exifInterface.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
            if (data.date == null || data.date.isEmpty()) {
                data.date = exifInterface.getAttribute(ExifInterface.TAG_DATETIME);
            }
            // getAttribute() sanitizes ASCII control characters (newlines -> '?'),
            // so decode the raw bytes to keep the parameter dump's line breaks.
            data.description = ExifDescriptionDecoder.decode(
                    exifInterface.getAttributeBytes(ExifInterface.TAG_IMAGE_DESCRIPTION));

            // Fallback for files without EXIF dimensions (HEIC with stripped
            // EXIF, foreign files): use dimensions the viewer already decoded,
            // otherwise decode bounds only, no pixel allocation.
            if (data.width == null || data.length == null) {
                if (knownDimensions != null && knownDimensions.x > 0 && knownDimensions.y > 0) {
                    data.width = String.valueOf(knownDimensions.x);
                    data.length = String.valueOf(knownDimensions.y);
                } else {
                    try (InputStream boundsStream = contentResolver.openInputStream(uri)) {
                        if (boundsStream != null) {
                            BitmapFactory.Options opts = new BitmapFactory.Options();
                            opts.inJustDecodeBounds = true;
                            BitmapFactory.decodeStream(boundsStream, null, opts);
                            if (opts.outWidth > 0 && opts.outHeight > 0) {
                                data.width = String.valueOf(opts.outWidth);
                                data.length = String.valueOf(opts.outHeight);
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            if (data.width != null && data.length != null) {
                double pixels = Double.parseDouble(data.width) * Double.parseDouble(data.length);
                if (pixels > 0) data.megapixels = resources.getString(R.string.gallery_exif_megapixels, pixels / 1E6);
            }
            return data;
        } catch (Exception e) {
            Log.d("GalleryExif", "EXIF parse failed " + Log.getStackTraceString(e));
            return null;
        }
    }

}
