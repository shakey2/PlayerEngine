package com.player2.playerengine.telemetry;

import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * The run tag (user telemetry plan 6.3, ZAR-673 T1, orchestrator decision 2026-11-23): 128 random bits, made fresh by
 * every game run in which PlayerEngine loads. It is derived from nothing (not the account, the instance or any ID that
 * is sent) and never leaves this computer. The run writes it as one log line early in its start-up and as a detail of
 * every crash report its JVM writes ({@code SystemReportRunTagMixin}); while Diagnostics is on, the run records it with
 * its account and Diagnostics grant in {@code state.json} before collecting anything. At a later start a crash report is
 * used only when a scan of the whole file finds exactly one tag and that tag is the recorded one; no earlier run's log
 * file is read at all, and the pre-attach read of the current log starts at this run's own tag line (round 5, ZAR-676
 * R4-T1). Ownership is proven by the file itself, never inferred from times or order. The tag line and detail are
 * removed from everything extracted, bundled or shown.
 */
public final class TelemetryRunTag {
    /** The crash report detail key, and the start of the log line. */
    public static final String MARKER = "PlayerEngine Run Tag";
    /** A marker whose value is not a well-formed tag: it counts as a tag of its own, which no record holds. */
    public static final String UNREADABLE = "unreadable";
    /** Bytes that can follow the marker before a tag is decided: {@code ':'}, one optional space, 32 digits, one more. */
    public static final int VALUE_BYTES = 35;
    private static final @Nullable String CURRENT = newTag();

    private TelemetryRunTag() {
    }

    /** This JVM's tag, or null when no random tag could be made (then nothing of this run is ever authorized). */
    public static @Nullable String current() {
        return CURRENT;
    }

    /** A fresh tag: 16 bytes from {@link SecureRandom} as 32 lowercase hex digits, or null when that fails. */
    public static @Nullable String newTag() {
        try {
            byte[] b = new byte[16];
            new SecureRandom().nextBytes(b);
            StringBuilder s = new StringBuilder(32);
            for (byte x : b) {
                s.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
            }
            return s.toString();
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    /** The start-up log line's message (and the crash report detail as {@code key: value}). */
    public static String line(String tag) {
        return MARKER + ": " + tag;
    }

    /** True when {@code text} carries the marker (well-formed or not): such text is never extracted. */
    public static boolean marks(@Nullable String text) {
        return text != null && text.contains(MARKER);
    }

    /**
     * A byte-level reader of run tags (ZAR-676 R4-T1): it looks at every byte fed, whatever the lines are, so a tag in
     * an overlong line or across two reads is never missed. Every marker is reported with the position of its first byte
     * (counted from the first byte fed) and its tag: a colon, at most one space, then 32 lowercase hex digits not
     * followed by a letter or digit; anything else after a marker is reported as {@link #UNREADABLE}, so a damaged or
     * foreign tag can never leave a file with one authorized tag. The marker is ASCII, so in UTF-8 text it matches only
     * itself.
     */
    public static final class ByteScan {
        /** Receives each marker found: its tag (or {@link #UNREADABLE}) and the position of its first byte. */
        public interface Sink {
            void tag(String tag, long markerPos);
        }

        private static final byte[] M = MARKER.getBytes(StandardCharsets.US_ASCII);
        private static final int COLON = 0;
        private static final int SPACE_OR_DIGIT = 1;
        private static final int DIGITS = 2;
        private static final int AFTER = 3;

        private final Sink sink;
        private long pos;
        /** Marker bytes matched so far (its first letter occurs nowhere else in it, so a miss restarts at that byte). */
        private int matched;
        /** -1 while searching; otherwise the stage of the value after a marker. */
        private int stage = -1;
        private final StringBuilder digits = new StringBuilder(32);
        private long markerPos;

        public ByteScan(Sink sink) {
            this.sink = sink;
        }

        public void feed(byte[] b, int off, int len) {
            for (int i = off; i < off + len; i++) {
                step(b[i]);
                pos++;
            }
        }

        /** The end of the input: a tag whose 32 digits are complete stands; a cut value is unreadable. */
        public void finish() {
            if (stage == AFTER) {
                sink.tag(digits.toString(), markerPos);
            } else if (stage >= 0) {
                sink.tag(UNREADABLE, markerPos);
            }
            stage = -1;
        }

        private void step(byte x) {
            if (stage >= 0 && value(x)) {
                return;
            }
            // searching (or the byte that ended a value, which may start the next marker)
            if (x == M[matched]) {
                matched++;
            } else {
                matched = x == M[0] ? 1 : 0;
            }
            if (matched == M.length) {
                matched = 0;
                markerPos = pos - M.length + 1;
                stage = COLON;
                digits.setLength(0);
            }
        }

        /** Takes {@code x} into the value after a marker; false when {@code x} ended it (then it is searched again). */
        private boolean value(byte x) {
            switch (stage) {
                case COLON -> {
                    if (x == ':') {
                        stage = SPACE_OR_DIGIT;
                        return true;
                    }
                }
                case SPACE_OR_DIGIT -> {
                    if (x == ' ') {
                        stage = DIGITS;
                        return true;
                    }
                    if (hex(x)) {
                        digits.append((char) x);
                        stage = DIGITS;
                        return true;
                    }
                }
                case DIGITS -> {
                    if (hex(x)) {
                        digits.append((char) x);
                        if (digits.length() == 32) {
                            stage = AFTER;
                        }
                        return true;
                    }
                }
                default -> { // AFTER: the byte after the 32 digits
                    boolean alnum = (x >= '0' && x <= '9') || (x >= 'A' && x <= 'Z') || (x >= 'a' && x <= 'z');
                    sink.tag(alnum ? UNREADABLE : digits.toString(), markerPos);
                    stage = -1;
                    return false;
                }
            }
            sink.tag(UNREADABLE, markerPos);
            stage = -1;
            return false;
        }

        private static boolean hex(byte x) {
            return (x >= '0' && x <= '9') || (x >= 'a' && x <= 'f');
        }
    }
}
