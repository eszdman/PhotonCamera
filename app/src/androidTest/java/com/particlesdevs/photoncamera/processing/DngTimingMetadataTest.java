package com.particlesdevs.photoncamera.processing;

import android.graphics.Point;
import android.graphics.Rect;

import androidx.exifinterface.media.ExifInterface;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.particlesdevs.photoncamera.processing.render.Parameters;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class DngTimingMetadataTest {
    @Test
    public void dngCarriesOnlyCompletedStagesInXmp() throws Exception {
        Parameters p = new Parameters();
        p.rawSize = new Point(32, 32);
        p.sensorPix = new Rect(0, 0, 32, 32);
        p.mapSize = new Point(1, 1);
        p.gainMap = new float[]{1, 1, 1, 1};
        p.whitePoint = new float[]{1, 1, 1};
        p.exposureTime = 0.01;
        p.focalLength = 5;
        p.aperture = 2;
        p.iso = 100;
        assertNull(metadata(p).getAttributeBytes(ExifInterface.TAG_XMP));

        p.mergeTimeNs = 250_000_000L;
        p.mergeStages = " upload=2.5\n VulkanMergeGpuMs= combine=4.0";
        ExifInterface merged = metadata(p);
        String description = merged.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION);
        assertNotNull(description);
        assertTrue(description.contains("MergeTime=250ms"));
        assertTrue(description.contains("PostProcessingTime=0ms"));
        assertFalse(description.contains("VulkanMerge"));
        String xmp = new String(merged.getAttributeBytes(ExifInterface.TAG_XMP), StandardCharsets.UTF_8);
        assertEquals(ProcessingXmp.packet(ProcessingXmp.rdfDescription(p.processingStageDescription())), xmp);
    }

    private static ExifInterface metadata(Parameters p) throws Exception {
        DngCreator creator = new DngCreator();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            creator.setParameters(p);
            creator.setCompression(false);
            creator.writeBuffer(output, ByteBuffer.allocateDirect(32 * 32 * 2), 32, 32);
        } finally {
            creator.close();
        }
        return new ExifInterface(new ByteArrayInputStream(output.toByteArray()));
    }
}
