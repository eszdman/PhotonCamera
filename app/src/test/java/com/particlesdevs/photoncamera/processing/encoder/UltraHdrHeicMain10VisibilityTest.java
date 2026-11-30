package com.particlesdevs.photoncamera.processing.encoder;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class UltraHdrHeicMain10VisibilityTest {

    @Test
    public void exactGridOnApi36KeepsMain10Base() {
        assertTrue(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(4096, 3072, 36));
        assertTrue(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(4096, 2560, 37));
    }

    @Test
    public void paddedOrOlderBaseDowngradesTo8Bit() {
        assertFalse(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(4000, 3000, 36));
        assertFalse(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(4096, 3072, 35));
        assertFalse(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(0, 3072, 36));
    }
}
