package org.levimc.launcher.mcp;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Small ring buffer of the most recent MCP requests, shown live by the settings screen.
 *
 * <p>Only metadata is kept (tool or method, status, peer, duration). Arguments and the bearer
 * token are never recorded.</p>
 */
public final class McpRequestLog {
    private static final int CAPACITY = 100;

    /** One request as the settings screen renders it. */
    public static final class Entry {
        public final long timestamp;
        public final String operation;
        public final String status;
        public final String peer;
        public final long durationMs;

        Entry(long timestamp, String operation, String status, String peer, long durationMs) {
            this.timestamp = timestamp;
            this.operation = operation == null ? "" : operation;
            this.status = status == null ? "" : status;
            this.peer = peer == null ? "" : peer;
            this.durationMs = durationMs;
        }

        /** Single-line rendering for the settings list. */
        public String format() {
            String time = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(timestamp));
            String suffix = peer.isEmpty() ? "" : "  " + peer;
            return time + "  " + operation + "  " + status + "  " + durationMs + "ms" + suffix;
        }
    }

    private final ArrayDeque<Entry> entries = new ArrayDeque<>();

    /** Appends one request; oldest entries fall out once the buffer is full. */
    public synchronized void record(String operation, String status, String peer, long durationMs) {
        entries.addLast(new Entry(System.currentTimeMillis(), operation, status, peer, durationMs));
        while (entries.size() > CAPACITY) entries.removeFirst();
    }

    /** Newest first, at most {@code limit} entries. */
    public synchronized List<Entry> recent(int limit) {
        List<Entry> result = new ArrayList<>();
        java.util.Iterator<Entry> iterator = entries.descendingIterator();
        while (iterator.hasNext() && result.size() < Math.max(1, limit)) result.add(iterator.next());
        return result;
    }

    /** Drops every recorded request. */
    public synchronized void clear() {
        entries.clear();
    }
}
