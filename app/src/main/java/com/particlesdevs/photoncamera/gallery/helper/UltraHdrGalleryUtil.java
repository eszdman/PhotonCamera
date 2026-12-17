package com.particlesdevs.photoncamera.gallery.helper;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.net.Uri;
import android.os.Build;
import android.view.Display;
import android.view.WindowManager;

import com.particlesdevs.photoncamera.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Utilities for Ultra HDR display support in the gallery: device HDR
 * capability checks, cheap Ultra HDR JPEG detection via a header scan, and
 * window HDR color mode toggling.
 */
public final class UltraHdrGalleryUtil {

    private static final String TAG = "UltraHdrGalleryUtil";
    private static final int SCAN_BYTES = 256 * 1024;
    private static final byte[] XMP_NS = "http://ns.adobe.com/xap/1.0/\0"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HDRGM_NS = "hdr-gain-map".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MPF_SIG = new byte[]{'M', 'P', 'F', 0};
    private static final byte[] ISO_NS = "urn:iso:std:iso:ts:21496:-1"
            .getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ICC_SIG =
            {'I', 'C', 'C', '_', 'P', 'R', 'O', 'F', 'I', 'L', 'E', 0};

    private UltraHdrGalleryUtil() {
    }

    /**
     * Whether the gainmap can be rendered in HDR by HWUI: requires Android 14+
     * and an HDR capable display.
     */
    public static boolean isDeviceHdrCapable(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return false;
        }
        try {
            WindowManager windowManager =
                    (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (windowManager == null) {
                return false;
            }
            Display display = windowManager.getDefaultDisplay();
            return display != null && display.isHdr();
        } catch (Exception e) {
            Log.d(TAG, "HDR capability check failed: " + e);
            return false;
        }
    }

    /**
     * Cheap detection of an Ultra HDR (ISO 21496-1) JPEG: scans the first
     * 64 KB of the file for the MPF APP2 segment, the hdrgm XMP packet or
     * the ISO 21496-1 APP2 segment. Never decodes image data.
     */
    public static boolean isUltraHdrJpeg(Context context, Uri uri) {
        return isUltraHdrImage(context, uri);
    }

    /**
     * Format-agnostic Ultra HDR detection: JPEG (APP1 XMP / APP2 MPF /
     * ISO 21496-1) or HEIF (gain-map XMP / {@code auxC} ISO URN /
     * {@code hdr-gain-map} namespace). Never decodes image data.
     */
    public static boolean isUltraHdrImage(Context context, Uri uri) {
        return scanHeader(context, uri).ultraHdr;
    }

    /** Cheap wide-gamut detection used by the viewer's window color mode. */
    public static boolean isWideGamutImage(Context context, Uri uri) {
        return scanHeader(context, uri).wideGamut;
    }

    /** Result of one 256 KB header scan. */
    public static final class HeaderState {
        public final boolean ultraHdr;
        public final boolean wideGamut;

        HeaderState(boolean ultraHdr, boolean wideGamut) {
            this.ultraHdr = ultraHdr;
            this.wideGamut = wideGamut;
        }
    }

    /**
     * Reads one header window and returns both Ultra HDR and wide-gamut state,
     * so a viewer page does not read the same file twice before it binds.
     */
    public static HeaderState scanHeader(Context context, Uri uri) {
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) {
                return new HeaderState(false, false);
            }
            byte[] buffer = new byte[SCAN_BYTES];
            int total = 0;
            int read;
            while (total < buffer.length
                    && (read = in.read(buffer, total, buffer.length - total)) > 0) {
                total += read;
            }
            if (isHeifHeader(buffer, total)) {
                return new HeaderState(containsHeifGainMapMarkers(buffer, total),
                        containsHeifWideGamut(buffer, total));
            }
            return new HeaderState(containsUltraHdrMarkers(buffer, total),
                    containsWideGamutJpegMarkers(buffer, total));
        } catch (IOException e) {
            return new HeaderState(false, false);
        }
    }

    /**
     * Scans JPEG marker segments for Ultra HDR signatures:
     * APP1 (XMP) with the hdrgm namespace, APP2 with the MPF signature, or
     * APP2 with the ISO 21496-1 URN.
     */
    public static boolean containsUltraHdrMarkers(byte[] data, int length) {
        if (data == null || length < 4) {
            return false;
        }
        int pos = 0;
        while (pos + 4 <= length) {
            if ((data[pos] & 0xFF) != 0xFF) {
                pos++;
                continue;
            }
            int marker = data[pos + 1] & 0xFF;
            if (marker == 0xD8 || marker == 0xD9) {
                pos += 2;
                continue;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                pos += 2;
                continue;
            }
            int segmentLength = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (segmentLength < 2 || pos + 2 + segmentLength > length) {
                break;
            }
            int start = pos + 4;
            int end = pos + 2 + segmentLength;
            if (marker == 0xE1) {
                if (startsWith(data, start, end, XMP_NS)
                        && indexOf(data, start, end, HDRGM_NS) >= 0) {
                    return true;
                }
            } else if (marker == 0xE2) {
                if (startsWith(data, start, end, MPF_SIG)
                        || startsWith(data, start, end, ISO_NS)) {
                    return true;
                }
            }
            pos += 2 + segmentLength;
        }
        return false;
    }

    /**
     * Scans a HEIF header for Ultra HDR gain-map signatures: the
     * {@code hdr-gain-map} XMP namespace or the ISO 21496-1 {@code auxC} URN
     * written by the manual HEIF mux. Never decodes image data.
     */
    public static boolean containsHeifGainMapMarkers(byte[] data, int length) {
        if (data == null || length < 12) {
            return false;
        }
        if (!isHeifHeader(data, length)) {
            return false;
        }
        return indexOf(data, 0, length, HDRGM_NS) >= 0
                || indexOf(data, 0, length, ISO_NS) >= 0;
    }

    /**
     * Scans JPEG APP2 ICC_PROFILE segments. An embedded RGB profile that is
     * not profiled as sRGB means the pixels are wide gamut (the app writes a
     * Display P3 profile containing the compact profile's {@code sP3C}
     * description).
     */
    public static boolean containsWideGamutJpegMarkers(byte[] data, int length) {
        if (data == null || length < 4) {
            return false;
        }
        int pos = 0;
        while (pos + 4 <= length) {
            if ((data[pos] & 0xFF) != 0xFF) {
                pos++;
                continue;
            }
            int marker = data[pos + 1] & 0xFF;
            if (marker == 0xD8 || marker == 0xD9) {
                pos += 2;
                continue;
            }
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                pos += 2;
                continue;
            }
            int segmentLength = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (segmentLength < 2 || pos + 2 + segmentLength > length) {
                break;
            }
            int start = pos + 4;
            int end = pos + 2 + segmentLength;
            if (marker == 0xE2 && startsWith(data, start, end, ICC_SIG)) {
                int profileStart = start + ICC_SIG.length + 2;
                if (profileStart + 132 < end) {
                    // ICC header: model at +12, tag count at +128.
                    boolean rgb = data[profileStart + 16] == 'R'
                            && data[profileStart + 17] == 'G'
                            && data[profileStart + 18] == 'B'
                            && data[profileStart + 19] == ' ';
                    int tagCount = ((data[profileStart + 128] & 0xFF) << 24)
                            | ((data[profileStart + 129] & 0xFF) << 16)
                            | ((data[profileStart + 130] & 0xFF) << 8)
                            | (data[profileStart + 131] & 0xFF);
                    if (rgb && tagCount > 0 && tagCount < 256) {
                        String desc = new String(data, profileStart, end - profileStart,
                                StandardCharsets.ISO_8859_1);
                        if (!desc.contains("sRGB")) {
                            return true;
                        }
                    }
                }
            }
            pos += 2 + segmentLength;
        }
        return false;
    }

    /**
     * Finds a HEIF {@code colr} property with Display P3 primaries (12) or an
     * embedded ICC profile. A simple byte scan is enough for the header window:
     * the property box carries {@code colr} + {@code nclx}/{@code prof}.
     */
    public static boolean containsHeifWideGamut(byte[] data, int length) {
        if (data == null || length < 16) {
            return false;
        }
        for (int i = 0; i + 12 <= length; i++) {
            if (data[i] != 'c' || data[i + 1] != 'o' || data[i + 2] != 'l'
                    || data[i + 3] != 'r') {
                continue;
            }
            if (data[i + 4] == 'p' && data[i + 5] == 'r' && data[i + 6] == 'o'
                    && data[i + 7] == 'f') {
                return true;
            }
            if (data[i + 4] == 'n' && data[i + 5] == 'c' && data[i + 6] == 'l'
                    && data[i + 7] == 'x' && i + 10 < length) {
                int primaries = ((data[i + 8] & 0xFF) << 8) | (data[i + 9] & 0xFF);
                if (primaries == 12 || primaries == 11) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean isHeifHeader(byte[] data, int length) {
        if (data == null || length < 12) {
            return false;
        }
        // size(4) + 'ftyp'(4) + major_brand(4); brands: heic/heix/hevc/hevx/mif1/msf1.
        return data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p';
    }

    /**
     * Toggles the window HDR color mode. HWUI automatically applies a
     * bitmap's gainmap when it is drawn on a hardware canvas inside an
     * {@link ActivityInfo#COLOR_MODE_HDR} window.
     */
    public static void setWindowHdr(Activity activity, boolean enabled) {
        setWindowColorMode(activity,
                enabled ? ActivityInfo.COLOR_MODE_HDR : ActivityInfo.COLOR_MODE_DEFAULT);
    }

    /**
     * Sets the window color mode. HDR lets HWUI apply a bitmap gain map on a
     * hardware canvas; WIDE_COLOR_GAMUT lets SDR Display P3 surfaces show
     * their full gamut on capable panels.
     */
    public static void setWindowColorMode(Activity activity, int colorMode) {
        if (activity == null) {
            return;
        }
        try {
            activity.getWindow().setColorMode(colorMode);
        } catch (Exception e) {
            Log.d(TAG, "Failed to set window color mode: " + e);
        }
    }

    private static boolean startsWith(byte[] data, int start, int end, byte[] prefix) {
        if (end - start < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[start + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static int indexOf(byte[] data, int start, int end, byte[] needle) {
        for (int i = start; i + needle.length <= end; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return i;
            }
        }
        return -1;
    }
}
