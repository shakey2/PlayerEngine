package com.player2.playerengine.telemetry.collect;

import java.util.Collection;
import java.util.Map;

/**
 * The result of building a log extract (the session extract from the spool).
 * {@link #text()} is {@code null} when the build was interrupted: a partial extract is never handed out as complete.
 * {@link #summary()} reports the bounds used (bytes read, lines kept and dropped, budgets hit) and the redaction counts.
 */
public final class LogExtract {
    private final boolean complete;
    private final byte[] text;
    private final int lines;
    private final Map<String, Object> summary;

    LogExtract(boolean complete, byte[] text, int lines, Map<String, Object> summary) {
        this.complete = complete;
        this.text = text;
        this.lines = lines;
        this.summary = summary;
    }

    /** False when the build was cancelled part-way; then {@link #text()} is {@code null}. */
    public boolean complete() {
        return complete;
    }

    /** UTF-8 extract, one kept line per line, or {@code null} when not complete. */
    public byte[] text() {
        return text;
    }

    public int lines() {
        return lines;
    }

    public Map<String, Object> summary() {
        return summary;
    }

    public String summaryJson() {
        return json(summary);
    }

    /** Minimal JSON writer for the summary maps (strings, numbers, booleans, lists, maps). */
    static String json(Object o) {
        StringBuilder b = new StringBuilder();
        write(b, o);
        return b.toString();
    }

    private static void write(StringBuilder b, Object o) {
        if (o == null) {
            b.append("null");
        } else if (o instanceof Number || o instanceof Boolean) {
            b.append(o);
        } else if (o instanceof Map<?, ?> m) {
            b.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) {
                    b.append(',');
                }
                first = false;
                quote(b, String.valueOf(e.getKey()));
                b.append(':');
                write(b, e.getValue());
            }
            b.append('}');
        } else if (o instanceof Collection<?> c) {
            b.append('[');
            boolean first = true;
            for (Object x : c) {
                if (!first) {
                    b.append(',');
                }
                first = false;
                write(b, x);
            }
            b.append(']');
        } else {
            quote(b, o.toString());
        }
    }

    private static void quote(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        b.append('"');
    }
}
