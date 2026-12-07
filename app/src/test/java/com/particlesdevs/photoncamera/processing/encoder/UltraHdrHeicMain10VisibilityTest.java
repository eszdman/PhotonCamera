package com.particlesdevs.photoncamera.processing.encoder;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class UltraHdrHeicMain10VisibilityTest {

    @Test
    public void api36KeepsMain10BaseForArbitrarySizes() {
        assertTrue(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(4096, 3072, 36));
        assertTrue(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(6944, 9248, 36));
        assertTrue(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(4000, 3000, 37));
    }

    @Test
    public void olderApiOrInvalidSizeDowngradesTo8Bit() {
        assertFalse(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(4096, 3072, 35));
        assertFalse(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(0, 3072, 36));
        assertFalse(UltraHdrHeicEncoder.tenBitBaseKeepsGainMap(4096, 0, 36));
    }
}
