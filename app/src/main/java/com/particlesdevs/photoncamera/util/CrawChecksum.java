package com.particlesdevs.photoncamera.util;

import android.os.Build;

import java.util.zip.CRC32C;
import java.util.zip.Checksum;

/** CRAW payload CRC (Castagnoli). Android provides CRC32C starting at API 34. */
public final class CrawChecksum implements Checksum {
    private int crc = -1;

    public static Checksum create() {
        return Build.VERSION.SDK_INT >= 34 ? new CRC32C() : new CrawChecksum();
    }

    private CrawChecksum() {}

    @Override public void reset() { crc = -1; }
    @Override public long getValue() { return Integer.toUnsignedLong(~crc); }
    @Override public void update(int value) { crc = (crc >>> 8) ^ Table.VALUES[(crc ^ value) & 255]; }
    @Override public void update(byte[] bytes, int offset, int length) {
        for (int i = offset; i < offset + length; i++) update(bytes[i]);
    }

    private static final class Table {
        static final int[] VALUES = new int[256];
        static {
            for (int i = 0; i < VALUES.length; i++) {
                int crc = i;
                for (int bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ ((crc & 1) == 0 ? 0 : 0x82f63b78);
                VALUES[i] = crc;
            }
        }
    }
}
