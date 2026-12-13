package com.particlesdevs.photoncamera.util;

import org.junit.Test;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class RecentLogBufferTest {
    @Test
    public void snapshotPreservesOrderAndFormattingWithoutConsumingEntries() throws Exception {
        RecentLogBuffer logs = new RecentLogBuffer();
        logs.add("D", "Camera", "Starting");
        logs.add("E", "Capture", "Failed\n  at test:42");
        RecentLogBuffer.Entry[] snapshot = logs.snapshot();
        logs.add("I", "Camera", "Restarting");

        StringWriter out = new StringWriter();
        for (RecentLogBuffer.Entry entry : snapshot) entry.writeTo(out);
        String timestamp = "\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} ";
        assertTrue(out.toString().matches(timestamp + "D/Camera: Starting\n"
                + timestamp + "E/Capture: Failed\n  at test:42\n"));
        assertEquals(3, logs.snapshot().length);
    }

    @Test
    public void evictsOldestEntriesAtBothLimits() {
        RecentLogBuffer logs = new RecentLogBuffer();
        for (int i = 0; i <= RecentLogBuffer.MAX_ENTRIES; i++) {
            logs.add("D", "Test", Integer.toString(i));
        }
        RecentLogBuffer.Entry[] snapshot = logs.snapshot();
        assertEquals(RecentLogBuffer.MAX_ENTRIES, snapshot.length);
        assertEquals("D/Test: 1", snapshot[0].text);

        String large = "x".repeat(RecentLogBuffer.MAX_CHARS / 2);
        logs.add("W", "First", large);
        logs.add("W", "Second", large);
        assertEquals(1, logs.snapshot().length);
        assertTrue(logs.snapshot()[0].text.startsWith("W/Second: "));
    }

    @Test
    public void oversizedEntryIsTruncatedOnlyInMemoryAndRemainsValidUtf8() {
        RecentLogBuffer logs = new RecentLogBuffer();
        String prefix = "I/Test: ";
        String message = "x".repeat(RecentLogBuffer.MAX_CHARS - prefix.length() - 2) + "📷more";
        RecentLogBuffer.Entry forDisk = logs.add("I", "Test", message);
        String stored = logs.snapshot()[0].text;
        assertEquals(prefix + message, forDisk.text);
        assertTrue(stored.length() <= RecentLogBuffer.MAX_CHARS);
        assertTrue(stored.endsWith("…"));
        assertTrue(StandardCharsets.UTF_8.newEncoder().canEncode(stored));
    }
}
