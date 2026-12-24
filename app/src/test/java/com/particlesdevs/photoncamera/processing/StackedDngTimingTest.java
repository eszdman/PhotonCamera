//
// Created by eszdman on 20.11.2026.
//

package com.particlesdevs.photoncamera.processing;

import com.particlesdevs.photoncamera.api.ParseExif;
import com.particlesdevs.photoncamera.api.Settings;
import com.particlesdevs.photoncamera.app.PhotonCamera;
import com.particlesdevs.photoncamera.processing.render.Parameters;
import com.particlesdevs.photoncamera.settings.PreferenceKeys;
import com.particlesdevs.photoncamera.settings.SettingsManager;

import org.junit.Test;
import org.mockito.MockedStatic;

import java.io.StringReader;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

public class StackedDngTimingTest {
    @Test
    public void dngAndRenderedStillReportTheStagesCompletedForEachOutput() {
        Path path = Paths.get("shot.dng");
        ByteBuffer pixels = ByteBuffer.allocate(2);
        Parameters parameters = mock(Parameters.class, CALLS_REAL_METHODS);
        parameters.mergeTimeNs = 250_000_000L;
        try (MockedStatic<ImageSaver.Util> saver = mockStatic(ImageSaver.Util.class)) {
            saver.when(() -> ImageSaver.Util.saveSingleRaw(path, pixels, parameters)).thenAnswer(call -> {
                assertEquals("TotalProcessingTime=250ms\n MergeTime=250ms\n PostProcessingTime=0ms",
                        parameters.processingTimeDescription());
                return true;
            });
            saver.when(() -> ImageSaver.Util.saveStackedRaw(path, pixels, parameters))
                    .thenCallRealMethod();
            assertTrue(ImageSaver.Util.saveStackedRaw(path, pixels, parameters));
        }
        parameters.postProcessingTimeNs = 85_000_000L;
        assertEquals("TotalProcessingTime=335ms\n MergeTime=250ms\n PostProcessingTime=85ms",
                parameters.processingTimeDescription());
    }

    @Test
    public void renderedCaptureKeepsStageValuesInOrderedXmpAndTotalsInDescription() throws Exception {
        Parameters parameters = mock(Parameters.class, CALLS_REAL_METHODS);
        parameters.mergeTimeNs = 250_000_000;
        parameters.postProcessingTimeNs = 85_000_000;
        parameters.mergeStages = " javaSetup=1.5\n VulkanMergeGpuMs= upload=2.0\n HalideWorkerOverlapMs= matchFrames=3.0";
        parameters.postStages = "A&B=20.0";
        parameters.postGpuStages = "A&B=18.5";
        ParseExif.ExifData data = new ParseExif.ExifData();
        try (MockedStatic<PhotonCamera> camera = mockStatic(PhotonCamera.class)) {
            // Mocking PreferenceKeys can initialize its resource-backed keys for the entire test JVM.
            camera.when(() -> PhotonCamera.getStringStatic(anyInt()))
                    .thenAnswer(call -> "key_" + call.getArgument(0));
            try (MockedStatic<PreferenceKeys> preferences = mockStatic(PreferenceKeys.class)) {
                camera.when(PhotonCamera::getSettings).thenReturn(new Settings());
                SettingsManager manager = mock(SettingsManager.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
                camera.when(PhotonCamera::getSettingsManagerStatic).thenReturn(manager);
                data.setRenderedProcessing(parameters);
            }
        }
        assertTrue(data.IMAGE_DESCRIPTION.contains("TotalProcessingTime=335ms\n MergeTime=250ms\n PostProcessingTime=85ms"));
        assertTrue(data.IMAGE_DESCRIPTION.contains("FrameCount="));
        assertFalse(data.IMAGE_DESCRIPTION.contains("WallMs="));
        assertFalse(data.IMAGE_DESCRIPTION.contains("GpuMs="));
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        NodeList stages = factory.newDocumentBuilder().parse(new InputSource(new StringReader(
                ProcessingXmp.packet(data.timingRdf)))).getElementsByTagNameNS(
                "http://www.w3.org/1999/02/22-rdf-syntax-ns#", "li");
        assertEquals(5, stages.getLength());
        Element gpu = (Element) stages.item(4);
        String namespace = gpu.lookupNamespaceURI("photon");
        assertEquals("VulkanPostGpuMs", gpu.getAttributeNS(namespace, "Group"));
        assertEquals("A&B", gpu.getAttributeNS(namespace, "Stage"));
        assertEquals("18.5", gpu.getAttributeNS(namespace, "Milliseconds"));
    }

    @Test
    public void renderedSingleFrameShowsZeroMergeTime() {
        Parameters parameters = mock(Parameters.class, CALLS_REAL_METHODS);
        parameters.postProcessingTimeNs = 85_000_000L;
        assertEquals("TotalProcessingTime=85ms\n MergeTime=0ms\n PostProcessingTime=85ms",
                parameters.processingTimeDescription());
    }
}
