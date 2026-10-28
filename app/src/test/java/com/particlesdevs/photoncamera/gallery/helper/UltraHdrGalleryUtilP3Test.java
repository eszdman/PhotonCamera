package com.particlesdevs.photoncamera.gallery.helper;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class UltraHdrGalleryUtilP3Test {

    private static byte[] segment(int marker, byte[] payload) {
        int len = payload.length + 2;
        byte[] out = new byte[4 + payload.length];
        out[0] = (byte) 0xFF;
        out[1] = (byte) marker;
        out[2] = (byte) (len >> 8);
        out[3] = (byte) len;
        System.arraycopy(payload, 0, out, 4, payload.length);
        return out;
    }

    private static byte[] jpegWithIcc(String description) {
        ByteArrayOutputStream profile = new ByteArrayOutputStream();
        byte[] header = new byte[132];
        header[16] = 'R';
        header[17] = 'G';
        header[18] = 'B';
        header[19] = ' ';
        header[128] = 0;
        header[129] = 0;
        header[130] = 0;
        header[131] = 1;
        profile.write(header, 0, header.length);
        byte[] text = description.getBytes(StandardCharsets.ISO_8859_1);
        profile.write(text, 0, text.length);
        byte[] payload = new byte[12 + 2 + profile.size()];
        byte[] sig = {'I', 'C', 'C', '_', 'P', 'R', 'O', 'F', 'I', 'L', 'E', 0};
        System.arraycopy(sig, 0, payload, 0, sig.length);
        payload[12] = 1;
        payload[13] = 1;
        System.arraycopy(profile.toByteArray(), 0, payload, 14, profile.size());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF);
        out.write(0xD8);
        byte[] app0 = segment(0xE0, "JFIF\0".getBytes(StandardCharsets.US_ASCII));
        out.write(app0, 0, app0.length);
        byte[] app2 = segment(0xE2, payload);
        out.write(app2, 0, app2.length);
        out.write(0xFF);
        out.write(0xD9);
        return out.toByteArray();
    }

    @Test
    public void detectsDisplayP3IccProfile() {
        byte[] p3 = jpegWithIcc("Display P3 sP3C");
        assertTrue(UltraHdrGalleryUtil.containsWideGamutJpegMarkers(p3, p3.length));
        byte[] srgb = jpegWithIcc("sRGB IEC61966-2.1");
        assertFalse(UltraHdrGalleryUtil.containsWideGamutJpegMarkers(srgb, srgb.length));
    }

    @Test
    public void detectsP3HeifColr() {
        byte[] data = new byte[64];
        int p = 20;
        data[p] = 'c'; data[p + 1] = 'o'; data[p + 2] = 'l'; data[p + 3] = 'r';
        data[p + 4] = 'n'; data[p + 5] = 'c'; data[p + 6] = 'l'; data[p + 7] = 'x';
        data[p + 8] = 0; data[p + 9] = 12;
        assertTrue(UltraHdrGalleryUtil.containsHeifWideGamut(data, data.length));

        data[p + 9] = 1;
        assertFalse(UltraHdrGalleryUtil.containsHeifWideGamut(data, data.length));
    }
}
