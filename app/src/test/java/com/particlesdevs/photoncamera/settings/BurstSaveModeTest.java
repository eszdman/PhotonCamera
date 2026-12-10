package com.particlesdevs.photoncamera.settings;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class BurstSaveModeTest {
    @Test public void legacySwitchAndPerLensValuesPreserveBehavior() {
        for (Object on : new Object[]{"1", "true", Boolean.TRUE})
            assertEquals(BurstSaveMode.ZIP, BurstSaveMode.parse(on));
        for (Object off : new Object[]{null, "0", "false", Boolean.FALSE, "unknown"})
            assertEquals(BurstSaveMode.OFF, BurstSaveMode.parse(off));
    }

    @Test public void migrationIsIdempotentForAllCurrentValues() {
        for (BurstSaveMode mode : BurstSaveMode.values())
            assertEquals(mode, BurstSaveMode.parse(mode.value));
    }
}
