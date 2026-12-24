package com.particlesdevs.photoncamera.api;

import android.content.Context;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.location.Location;
import android.os.Build;
import com.particlesdevs.photoncamera.util.Log;
import androidx.exifinterface.media.ExifInterface;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.ImagePath;
import com.particlesdevs.photoncamera.control.LocationProvider;
import com.particlesdevs.photoncamera.processing.ProcessingXmp;
import com.particlesdevs.photoncamera.processing.parameters.IsoExpoSelector;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

import static android.hardware.camera2.CaptureResult.*;
import static androidx.exifinterface.media.ExifInterface.*;

public class ParseExif {
    public static final SimpleDateFormat sFormatter;
    private static final String TAG = "ParseExif";

    static {
        sFormatter = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
        sFormatter.setTimeZone(TimeZone.getDefault());
    }

    public static String getTime(long exposureTime) {
        String out;
        long sec = 1000000000;
        double time = (double) (exposureTime) / sec;
        out = String.valueOf((time));
        return out;
    }

    public static String resultget(CaptureResult res, Key<?> key) {
        Object out = res.get(key);
        if (out != null) return out.toString();
        else return "";
    }
    public static String requestget(CaptureRequest res, CaptureRequest.Key<?> key) {
        Object out = res.get(key);
        if (out != null) return out.toString();
        else return "";
    }

    public static ExifData parse(CaptureResult result, CaptureRequest request) {
        return parse(result, request, PhotonCamera.getCaptureController().cameraRotation, System.currentTimeMillis());
    }

    public static ExifData parse(CaptureResult result, CaptureRequest request, int rotation, long captureTimeMs) {
        ExifData data = new ExifData();
        String TAG = "ParseExif";
        Log.d(TAG, "Gravity rotation:" + PhotonCamera.getGravity().getRotation());
        int orientation = ORIENTATION_NORMAL;
        switch (rotation) {
            case 90:
                orientation = ExifInterface.ORIENTATION_ROTATE_90;
                break;
            case 180:
                orientation = ExifInterface.ORIENTATION_ROTATE_180;
                break;
            case 270:
                orientation = ExifInterface.ORIENTATION_ROTATE_270;
                break;
        }
        Log.d(TAG, "rotation:" + rotation);
        Log.d(TAG, "orientation:" + orientation);

        Integer iso = result.get(SENSOR_SENSITIVITY);
        int isonum = 100;
        if (iso != null) isonum = (int) (iso * IsoExpoSelector.getMPY());
        Log.d(TAG, "sensitivity:" + isonum);
        isonum = Math.min(65535,isonum);

        data.SENSITIVITY_TYPE = String.valueOf(ExifInterface.SENSITIVITY_TYPE_ISO_SPEED);
        data.PHOTOGRAPHIC_SENSITIVITY = String.valueOf(isonum);
        data.F_NUMBER = resultget(result, LENS_APERTURE);
        String focal = resultget(result, LENS_FOCAL_LENGTH);
        if (!focal.isEmpty()) {
            data.FOCAL_LENGTH = ((int) (100 * Double.parseDouble(focal))) + "/100";
        }
        data.APERTURE_VALUE = String.valueOf(result.get(LENS_APERTURE));
        String exposure = resultget(result, SENSOR_EXPOSURE_TIME);
        if (!exposure.isEmpty()) {
            data.EXPOSURE_TIME = getTime(Long.parseLong(exposure));
        }
        Long frameDuration = result.get(SENSOR_FRAME_DURATION);
        if (frameDuration != null) {
            data.FRAME_DURATION = getTime(frameDuration);
        }
        Integer awbMode = result.get(CONTROL_AWB_MODE);
        if (awbMode != null) {
            data.WHITE_BALANCE = (awbMode == CONTROL_AWB_MODE_AUTO) ? "0" : "1";
        }
        data.DATETIME = sFormatter.format(new Date(captureTimeMs));
        data.GPS_LOCATION = currentLocation();
        /*
        //saving for later use
        float sensorWidth = CameraFragment.mCameraCharacteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE).getWidth();
        String mm35 = String.valueOf((short) (36 * (result.get(LENS_FOCAL_LENGTH) / sensorWidth)));
        inter.setAttribute(TAG_FOCAL_LENGTH_IN_35MM_FILM, mm35);
        Log.d(TAG, "Saving 35mm FocalLength = " + mm35);
        */
        return data;
    }

    /** Read capture tags for a rendered derivative, never RAW orientation, dimensions or compression. */
    public static ExifData fromReprocessedDng(File dng) {
        return fromReprocessedDng(dng, null, null);
    }

    /** For old PhotonCamera merged DNGs, recover missing capture fields from the original DNG if present. */
    public static ExifData fromReprocessedDng(File dng, String displayName, File sourceDirectory) {
        Map<String, String> tags = readCaptureTags(dng);
        String description = tags.get(TAG_IMAGE_DESCRIPTION);
        if (description != null && (description.equals("PhotonCamera merged burst")
                || description.startsWith("PhotonCamera merged burst\n"))) {
            String stem = ImagePath.burstCaptureStem(displayName);
            if (stem != null && sourceDirectory != null && (!tags.containsKey(TAG_MAKE)
                    || !tags.containsKey(TAG_MODEL) || !tags.containsKey(TAG_F_NUMBER)
                    || !tags.containsKey(TAG_FOCAL_LENGTH) || !tags.containsKey(TAG_DATETIME))) {
                File original = new File(sourceDirectory, stem + ".dng");
                if (original.isFile()) {
                    Map<String, String> capture = readCaptureTags(original);
                    // Keep the merged DNG's ISO and exposure: they can differ from the capture DNG's.
                    for (String tag : new String[]{TAG_MAKE, TAG_MODEL, TAG_F_NUMBER, TAG_FOCAL_LENGTH,
                            TAG_DATETIME_ORIGINAL, TAG_DATETIME}) {
                        String value = capture.get(tag);
                        if (value != null) tags.putIfAbsent(tag, value);
                    }
                }
            }
            // The merged-DNG writer stores the capture date in TIFF DateTime, not DateTimeOriginal.
            if (!tags.containsKey(TAG_DATETIME_ORIGINAL)) {
                String date = tags.get(TAG_DATETIME);
                if (date == null) date = ImagePath.captureDateTime(stem);
                if (date != null) tags.put(TAG_DATETIME_ORIGINAL, date);
            }
        }
        ExifData data = new ExifData(tags.get(TAG_MAKE), tags.get(TAG_MODEL), tags.get(TAG_COPYRIGHT));
        data.SENSITIVITY_TYPE = tags.get(TAG_SENSITIVITY_TYPE);
        data.PHOTOGRAPHIC_SENSITIVITY = tags.get(TAG_PHOTOGRAPHIC_SENSITIVITY);
        data.F_NUMBER = ExifLensValues.repair(tags.get(TAG_F_NUMBER), false);
        data.FOCAL_LENGTH = ExifLensValues.repair(tags.get(TAG_FOCAL_LENGTH), true);
        data.APERTURE_VALUE = tags.get(TAG_APERTURE_VALUE);
        data.EXPOSURE_TIME = tags.get(TAG_EXPOSURE_TIME);
        data.WHITE_BALANCE = tags.get(TAG_WHITE_BALANCE);
        data.DATETIME_ORIGINAL = tags.get(TAG_DATETIME_ORIGINAL);
        data.DATETIME = tags.get(TAG_DATETIME);
        // PhotonCamera's DNG writer stores this capture timestamp in TIFF DateTime.
        String software = tags.get(TAG_SOFTWARE);
        if (data.DATETIME_ORIGINAL == null && software != null && software.startsWith("PhotonCamera")) {
            data.DATETIME_ORIGINAL = data.DATETIME;
        }
        if (data.DATETIME == null) data.DATETIME = data.DATETIME_ORIGINAL;
        return data;
    }

    private static Map<String, String> readCaptureTags(File dng) {
        Map<String, String> tags = new HashMap<>();
        try {
            // TinyDNG's camera writer places capture tags in IFD0 rather than the EXIF IFD.
            // Read those legacy files too; prefer AndroidX's standard tags whenever available.
            tags.putAll(DngCaptureMetadata.read(dng));
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Cannot read compatibility DNG metadata: " + e);
        }
        try {
            ExifInterface in = new ExifInterface(dng);
            for (String tag : new String[]{TAG_MAKE, TAG_MODEL, TAG_COPYRIGHT, TAG_SENSITIVITY_TYPE,
                    TAG_PHOTOGRAPHIC_SENSITIVITY, TAG_F_NUMBER, TAG_FOCAL_LENGTH, TAG_APERTURE_VALUE,
                    TAG_EXPOSURE_TIME, TAG_WHITE_BALANCE, TAG_DATETIME_ORIGINAL, TAG_DATETIME,
                    TAG_IMAGE_DESCRIPTION, TAG_SOFTWARE}) {
                String value = in.getAttribute(tag);
                // The TIFF reader preserves the description's line breaks.
                if (value != null && !value.isEmpty() && (!TAG_IMAGE_DESCRIPTION.equals(tag)
                        || !tags.containsKey(tag))) {
                    tags.put(tag, value);
                }
            }
        } catch (IOException | RuntimeException e) {
            // Optional EXIF must not discard an already-successful RAW render.
            Log.w(TAG, "Cannot read capture EXIF: " + e);
        }
        return tags;
    }

    /**
     * Current fix for EXIF geotagging, or null when "Save location" is off,
     * the permission is missing, or no fresh fix is available.
     */
    private static Location currentLocation() {
        try {
            if (!PreferenceKeys.isSaveLocationOn()) {
                return null;
            }
            Context context = PhotonCamera.getAppContext();
            if (context == null || !LocationProvider.hasPermission(context)) {
                return null;
            }
            LocationProvider provider = PhotonCamera.getLocationProvider();
            return provider != null ? provider.getLastLocation() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static void syncWithParameters(ExifData data, Parameters parameters) {
        data.PHOTOGRAPHIC_SENSITIVITY = String.valueOf(parameters.iso);
        data.FOCAL_LENGTH = ((int) (100 * parameters.focalLength)) + "/100";
        data.F_NUMBER = String.valueOf(parameters.aperture);
        data.APERTURE_VALUE = String.valueOf(parameters.aperture);
        data.EXPOSURE_TIME = getTime((long) (parameters.exposureTime * 1000000000L));
        data.IMAGE_DESCRIPTION = parameters.toString();
    }

    public static ExifInterface setJpegAttributes(File file, ExifData data) {
        return setAllAttributes(file, data, true);
    }

    public static ExifInterface setAllAttributes(File file, ExifData data) {
        return setAllAttributes(file, data, false);
    }

    private static ExifInterface setAllAttributes(File file, ExifData data, boolean jpeg) {
        ExifInterface inter = null;
        try {
            inter = new ExifInterface(file);
        } catch (IOException e) {
            e.printStackTrace();
            return inter;
        }
        inter.setAttribute(TAG_SENSITIVITY_TYPE, data.SENSITIVITY_TYPE);
        inter.setAttribute(TAG_PHOTOGRAPHIC_SENSITIVITY, data.PHOTOGRAPHIC_SENSITIVITY);
        inter.setAttribute(TAG_F_NUMBER, data.F_NUMBER);
        inter.setAttribute(TAG_FOCAL_LENGTH, data.FOCAL_LENGTH);
        inter.setAttribute(TAG_COPYRIGHT, data.COPYRIGHT);
        inter.setAttribute(TAG_APERTURE_VALUE, data.APERTURE_VALUE);
        inter.setAttribute(TAG_EXPOSURE_TIME, data.EXPOSURE_TIME);
        inter.setAttribute(ExifInterface.TAG_DATETIME, data.DATETIME);
        if (data.DATETIME_ORIGINAL != null) inter.setAttribute(TAG_DATETIME_ORIGINAL, data.DATETIME_ORIGINAL);
        inter.setAttribute(TAG_MODEL, data.MODEL);
        inter.setAttribute(TAG_MAKE, data.MAKE);
        // Rendering has already rotated the pixels. Compression is not a JPEG quality tag.
        inter.setAttribute(TAG_ORIENTATION, Integer.toString(ORIENTATION_NORMAL));
        inter.setAttribute(TAG_COMPRESSION, null);
        inter.setAttribute(TAG_LIGHT_SOURCE, null); // Drop the synthetic unknown default from the stub.
        inter.setAttribute(TAG_COLOR_SPACE, data.COLOR_SPACE != null ? data.COLOR_SPACE : "1"); // sRGB unless overridden (e.g. P3 stills)
        inter.setAttribute(TAG_EXIF_VERSION, "0231");
        inter.setAttribute(TAG_IMAGE_DESCRIPTION, data.IMAGE_DESCRIPTION);
        if (data.WHITE_BALANCE != null) inter.setAttribute(TAG_WHITE_BALANCE, data.WHITE_BALANCE);
        if (data.GPS_LOCATION != null) inter.setGpsInfo(data.GPS_LOCATION);
        // JPEG gets dimensions from SOF + ExifIFD; HEIC also uses the TIFF fields.
        inter.setAttribute(TAG_IMAGE_WIDTH, jpeg ? null : data.IMAGE_WIDTH);
        inter.setAttribute(TAG_IMAGE_LENGTH, jpeg ? null : data.IMAGE_LENGTH);
        if (data.IMAGE_WIDTH != null) inter.setAttribute(TAG_PIXEL_X_DIMENSION, data.IMAGE_WIDTH);
        if (data.IMAGE_LENGTH != null) inter.setAttribute(TAG_PIXEL_Y_DIMENSION, data.IMAGE_LENGTH);
        return inter;
    }

    // 1x1 grayscale JPEG. Only the resulting metadata segment is retained.
    private static final byte[] EXIF_TEMPLATE = java.util.Base64.getDecoder().decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAABAAEBAREA/8QAFAABAAAAAAAAAAAAAAAAAAAAAP/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AP//Z");

    /**
     * Builds a standalone EXIF APP1 segment (marker+length+payload) carrying
     * exactly the tags {@link #setAllAttributes} writes, by stamping a tiny
     * stub JPEG: ~KBs of file I/O instead of roundtripping a full-size JPEG
     * through a temp file. Null on any failure (callers keep their file
     * path as fallback).
     */
    public static byte[] buildApp1Segment(ExifData data) {
        return buildApp1Segment(data, true);
    }

    public static byte[] buildApp1Segment(ExifData data, boolean jpeg) {
        if (data == null) {
            return null;
        }
        File tmp = null;
        try {
            tmp = File.createTempFile("exif_app1_", ".jpg");
            Files.write(tmp.toPath(), EXIF_TEMPLATE);
            ExifInterface inter = jpeg ? setJpegAttributes(tmp, data) : setAllAttributes(tmp, data);
            if (inter != null) {
                inter.saveAttributes();
            }
            return extractApp1(Files.readAllBytes(tmp.toPath()));
        } catch (Exception e) {
            Log.e(TAG, "buildApp1Segment failed", e);
            return null;
        } finally {
            if (tmp != null) {
                // noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    /** Slices the first Exif APP1 segment (marker+length+payload), or null. */
    private static byte[] extractApp1(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4
                || jpeg[0] != (byte) 0xFF || jpeg[1] != (byte) 0xD8) {
            return null;
        }
        int pos = 2;
        while (pos + 4 <= jpeg.length) {
            while (pos < jpeg.length && jpeg[pos] != (byte) 0xFF) {
                return null;
            }
            while (pos + 1 < jpeg.length && jpeg[pos + 1] == (byte) 0xFF) {
                pos++; // fill bytes
            }
            if (pos + 1 >= jpeg.length) {
                return null;
            }
            int marker = jpeg[pos + 1] & 0xFF;
            pos += 2;
            if (marker == 0xD8 || marker == 0x01
                    || (marker >= 0xD0 && marker <= 0xD7)) {
                continue; // standalone markers carry no length
            }
            if (marker == 0xDA) {
                return null; // scan data: APP1 must precede entropy coding
            }
            if (pos + 2 > jpeg.length) {
                return null;
            }
            int len = ((jpeg[pos] & 0xFF) << 8) | (jpeg[pos + 1] & 0xFF);
            if (len < 2 || pos + len > jpeg.length) {
                return null;
            }
            if (marker == 0xE1 && len >= 8
                    && jpeg[pos + 2] == 'E' && jpeg[pos + 3] == 'x'
                    && jpeg[pos + 4] == 'i' && jpeg[pos + 5] == 'f'
                    && jpeg[pos + 6] == 0 && jpeg[pos + 7] == 0) {
                byte[] seg = new byte[2 + len];
                seg[0] = (byte) 0xFF;
                seg[1] = (byte) 0xE1;
                System.arraycopy(jpeg, pos, seg, 2, len);
                return seg;
            }
            pos += len;
        }
        return null;
    }

    public static int getOrientation(int cameraRotation) {
        Log.d(TAG, "Gravity rotation:" + PhotonCamera.getGravity().getRotation());
        Log.d(TAG, "Sensor rotation:" + PhotonCamera.getCaptureController().mSensorOrientation);
        int orientation = ORIENTATION_NORMAL;
        switch (cameraRotation) {
            case 90:
                orientation = ExifInterface.ORIENTATION_ROTATE_90;
                break;
            case 180:
                orientation = ExifInterface.ORIENTATION_ROTATE_180;
                break;
            case 270:
                orientation = ExifInterface.ORIENTATION_ROTATE_270;
                break;
        }
        return orientation;
    }

    public static class ExifData {
        public String timingRdf = "";

        public void setRenderedProcessing(Parameters parameters) {
            timingRdf = ProcessingXmp.rdfDescription(parameters.processingStageDescription());
            IMAGE_DESCRIPTION = parameters.descriptionWithTimingTotals();
        }

        public void setReplayProcessing(String description, String stageLines) {
            IMAGE_DESCRIPTION = description;
            timingRdf = ProcessingXmp.rdfDescription(stageLines);
        }

        public void setRenderedSize(int width, int height) {
            IMAGE_WIDTH = String.valueOf(width);
            IMAGE_LENGTH = String.valueOf(height);
        }

        public ExifData() { this(Build.BRAND, Build.MODEL, "PhotonCamera"); }

        private ExifData(String make, String model, String copyright) {
            MAKE = make;
            MODEL = model;
            COPYRIGHT = copyright;
        }

        public final String MODEL;
        public final String MAKE;
        public final String COPYRIGHT;
        public String DATETIME_ORIGINAL;
        public String SENSITIVITY_TYPE;
        public String APERTURE_VALUE;
        public String IMAGE_DESCRIPTION;
        public String DATETIME;
        public String EXPOSURE_TIME;
        public String F_NUMBER;
        public String FOCAL_LENGTH;
        public String PHOTOGRAPHIC_SENSITIVITY;
        public String WHITE_BALANCE;
        public String FRAME_DURATION;
        /** Rendered still dimensions in pixels; null = do not write. */
        public String IMAGE_WIDTH;
        public String IMAGE_LENGTH;
        /** GPS fix for geotagging; null = no location tags written. */
        public Location GPS_LOCATION;
        /** EXIF ColorSpace tag value; null writes the sRGB default ("1"). */
        public String COLOR_SPACE;
    }
}