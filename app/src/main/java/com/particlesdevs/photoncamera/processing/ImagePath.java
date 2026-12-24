package com.particlesdevs.photoncamera.processing;

import com.particlesdevs.photoncamera.util.FileManager;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ImagePath {
    private static final Pattern BURST_NAME = Pattern.compile(
            "(IMG_[0-9]{8}_[0-9]{6})(?:_[0-9]{3})?_burst(?:_[0-9]+)?(?: \\([0-9]+\\))?\\.(?:dng|craw|zip)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern VIDEO_NAME = Pattern.compile(
            "VID_([0-9]{8}_[0-9]{6})(?:_[0-9]+)?(?: \\([0-9]+\\))?\\.craw", Pattern.CASE_INSENSITIVE);
    private static final DateTimeFormatter CAPTURE_STEM = DateTimeFormatter
            .ofPattern("'IMG_'uuuuMMdd_HHmmss['_'SSS]", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter EXIF_DATE = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.ROOT);

    /** Original capture's stem for an app-named burst archive or merged DNG. */
    public static String burstCaptureStem(String name) {
        if (name == null) return null;
        Matcher match = BURST_NAME.matcher(name);
        return match.matches() ? match.group(1).toUpperCase(Locale.ROOT) : null;
    }

    public static String archiveCaptureDateTime(String name) {
        if (name == null) return null;
        Matcher video = VIDEO_NAME.matcher(name);
        return captureDateTime(video.matches() ? "IMG_" + video.group(1) : burstCaptureStem(name));
    }

    /** Decode the local capture time recorded in an app-generated image stem. */
    public static String captureDateTime(String stem) {
        if (stem == null) return null;
        try {
            return LocalDateTime.parse(stem, CAPTURE_STEM).format(EXIF_DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    public static String generateNewFileName(String prefix) {
        return prefix + "_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }



    public static Path newDNGFilePath() {
        return getNewImageFilePath("dng");
    }

    public static Path newImageFilePath() {
        return getNewImageFilePath("");
    }

    /** Queued shots can share a second. Use the same shutter time for all outputs. */
    static String zslStem(long captureTimeMs) {
        return new SimpleDateFormat("'IMG_'yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date(captureTimeMs));
    }

    public static Path getNewImageFilePath(String extension) {
        return imageFilePath(generateNewFileName("IMG"), extension);
    }

    static Path imageFilePath(String stem, String extension) {
        File dir = FileManager.sDCIM_CAMERA;
        if (extension.equalsIgnoreCase("dng")) {
            dir = FileManager.sPHOTON_RAW_DIR;
        }
        return dir.toPath().resolve(extension.isEmpty() ? stem : stem + '.' + extension);
    }

    public static Path getNewImageFolderPath() {
        File dir = FileManager.sPHOTON_RAW_DIR;
        return Paths.get(dir.getAbsolutePath(), generateNewFileName("IMG"));
    }

    public static Path getNewVideoFolderPath() {
        File dir = FileManager.sPHOTON_RAW_DIR;
        return Paths.get(dir.getAbsolutePath(), generateNewFileName("VID"));
    }
}
