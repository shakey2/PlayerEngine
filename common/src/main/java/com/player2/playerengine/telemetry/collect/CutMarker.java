package com.player2.playerengine.telemetry.collect;

/** Plan section 6.2 "Cut markers": one line, never scrubbed away, recognised by study scripts. */
public final class CutMarker {
    public static final long UNKNOWN_SEQ = Long.MIN_VALUE;
    /** Sequence numbers of lines read from the log text that predates the appender are negative (printed as pre). */
    public static final long PRE_ATTACH_SEQ_BASE = Long.MIN_VALUE / 2;
    public static final String PREFIX = "#~ TELEMETRY-CUT ";

    public static final String RING_OVERFLOW = "ring_overflow";
    public static final String LINE_CAP = "line_cap";
    public static final String QUEUE_FULL = "queue_full";
    public static final String READ_BUDGET = "read_budget";
    public static final String TIME_BUDGET = "time_budget";
    public static final String BUNDLE_CAP = "bundle_cap";
    public static final String MOD_LIST_CAP = "mod_list_cap";
    public static final String PREV_LOG_UNAVAILABLE = "prev_log_unavailable";

    private CutMarker() {
    }

    /** A negative count is written as {@code ?} (unknown, for example lines inside unread bytes). */
    public static String format(String kind, long droppedLines, long droppedBytes, String fromSeq, String toSeq) {
        return PREFIX + "kind=" + kind + " dropped_lines=" + count(droppedLines) + " dropped_bytes="
                + count(droppedBytes) + " from_seq=" + fromSeq + " to_seq=" + toSeq;
    }

    public static String format(String kind, long droppedLines, long droppedBytes, long fromSeq, long toSeq) {
        return format(kind, droppedLines, droppedBytes, seq(fromSeq), seq(toSeq));
    }

    public static boolean isMarker(String line) {
        return line.startsWith(PREFIX);
    }

    private static String count(long n) {
        return n < 0 ? "?" : Long.toString(n);
    }

    private static String seq(long n) {
        if (n == UNKNOWN_SEQ) {
            return "?";
        }
        return n < 0 ? "pre" : Long.toString(n);
    }
}
