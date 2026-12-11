package com.particlesdevs.photoncamera.util;

import java.io.IOException;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Process-local history, independent of the optional daily log file. */
final class RecentLogBuffer {
    static final int MAX_ENTRIES = 4096;
    static final int MAX_CHARS = 512 * 1024;
    private static final ThreadLocal<SimpleDateFormat> TIME = ThreadLocal.withInitial(
            () -> new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US));

    private final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private int chars;

    static final class Entry {
        final long timestamp;
        final String text;

        Entry(long timestamp, String text) {
            this.timestamp = timestamp;
            this.text = text;
        }

        // Format timestamps on the file/export worker, not on camera threads.
        void writeTo(Writer out) throws IOException {
            out.write(TIME.get().format(new Date(timestamp)));
            out.write(' ');
            out.write(text);
            out.write('\n');
        }
    }

    /** Keep a bounded copy but return the complete entry for the daily file. */
    synchronized Entry add(String level, String tag, String message) {
        Entry entry = new Entry(System.currentTimeMillis(), level + "/" + tag + ": " + message);
        Entry stored = entry;
        if (entry.text.length() > MAX_CHARS) {
            int end = MAX_CHARS - 1;
            if (Character.isHighSurrogate(entry.text.charAt(end - 1))) end--;
            stored = new Entry(entry.timestamp, entry.text.substring(0, end) + "…");
        }
        while (entries.size() >= MAX_ENTRIES || chars + stored.text.length() > MAX_CHARS) {
            chars -= entries.removeFirst().text.length();
        }
        entries.addLast(stored);
        chars += stored.text.length();
        return entry;
    }

    synchronized Entry[] snapshot() {
        return entries.toArray(new Entry[0]);
    }
}
