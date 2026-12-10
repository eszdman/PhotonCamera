package com.particlesdevs.photoncamera.processing;

import org.junit.Test;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import java.io.StringReader;
import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.Assert.*;

public class ProcessingXmpTest {
    private static final String PHOTON = "https://particlesdevs.com/ns/photoncamera/1.0/";
    private static final String RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";

    private static Element first(String xml, String namespace, String name) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return (Element) factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)))
                .getElementsByTagNameNS(namespace, name).item(0);
    }

    @Test public void burstInputsHaveProvenanceWithoutInventedTimings() throws Exception {
        for (String format : new String[]{"CRAW", "ZIP"}) {
            String packet = ProcessingXmp.burstInputPacket(format, 9);
            Element description = first(packet, RDF, "Description");
            assertEquals(format, description.getAttributeNS(PHOTON, "SourceFormat"));
            assertEquals("9", description.getAttributeNS(PHOTON, "FrameCount"));
            assertEquals("UnmergedCapture", description.getAttributeNS(PHOTON, "ProcessingStage"));
            assertNull(first(packet, PHOTON, "ProcessingTimings"));
        }
    }

    @Test public void replayTimingsFormValidXmpWithoutEscapingAwayTheValues() throws Exception {
        String rdf = ProcessingXmp.rdfDescription("\nVulkanPostWallMs= metadata&assets=1.2");
        Element sample = first(ProcessingXmp.packet(rdf), RDF, "li");
        assertEquals("VulkanPostWallMs", sample.getAttributeNS(PHOTON, "Group"));
        assertEquals("metadata&assets", sample.getAttributeNS(PHOTON, "Stage"));
        assertEquals("1.2", sample.getAttributeNS(PHOTON, "Milliseconds"));
    }
}
