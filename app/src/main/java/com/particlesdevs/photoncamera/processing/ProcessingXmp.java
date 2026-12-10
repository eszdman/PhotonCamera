package com.particlesdevs.photoncamera.processing;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** XMP for the stage timings reported by the native and Java capture pipelines. */
public final class ProcessingXmp {
    private static final byte[] IDENTIFIER = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);
    private static final String NAMESPACE = "https://particlesdevs.com/ns/photoncamera/1.0/";

    private ProcessingXmp() {}

    public static String rdfDescription(String stageLines) {
        StringBuilder rows = new StringBuilder();
        // Each timing line has the form "VulkanPostGpuMs= AMaZE=192.3 ...".
        for (String line : stageLines.split("\n")) {
            line = line.trim();
            int groupEnd = line.indexOf('=');
            if (groupEnd < 1) continue;
            String group = attribute(line.substring(0, groupEnd));
            for (String stage : line.substring(groupEnd + 1).trim().split("\\s+")) {
                int valueStart = stage.lastIndexOf('=');
                if (valueStart < 1) continue;
                rows.append("<rdf:li photon:Group=\"").append(group)
                        .append("\" photon:Stage=\"").append(attribute(stage.substring(0, valueStart)))
                        .append("\" photon:Milliseconds=\"").append(attribute(stage.substring(valueStart + 1)))
                        .append("\"/>\n");
            }
        }
        if (rows.length() == 0) return "";
        return "<rdf:Description rdf:about=\"\" xmlns:photon=\"" + NAMESPACE
                + "\"><photon:ProcessingTimings><rdf:Seq>\n" + rows
                + "</rdf:Seq></photon:ProcessingTimings></rdf:Description>\n";
    }

    private static String attribute(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    public static String packet(String rdfDescription) {
        return "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">"
                + rdfDescription + "</rdf:RDF></x:xmpmeta>";
    }

    /** RAW archives are saved before merge; record what was captured, not nonexistent processing timings. */
    public static String burstInputPacket(String format, int frameCount) {
        return packet("<rdf:Description rdf:about=\"\" xmlns:photon=\"" + NAMESPACE
                + "\" photon:SourceFormat=\"" + attribute(format) + "\" photon:FrameCount=\"" + frameCount
                + "\" photon:ProcessingStage=\"UnmergedCapture\"/>");
    }

    /** Standard JPEG XMP APP1. Keep the even-byte padding used by the gain-map container. */
    public static byte[] app1(byte[] packet) {
        int size = 2 + IDENTIFIER.length + packet.length;
        int padding = size & 1;
        if (size + padding > 0xffff) throw new IllegalArgumentException("XMP exceeds JPEG APP1 size");
        ByteBuffer out = ByteBuffer.allocate(2 + size + padding);
        out.putShort((short) 0xffe1).putShort((short) (size + padding)).put(IDENTIFIER).put(packet);
        if (padding != 0) out.put((byte) ' ');
        return out.array();
    }
}
