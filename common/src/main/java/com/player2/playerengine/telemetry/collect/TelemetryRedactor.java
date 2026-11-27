package com.player2.playerengine.telemetry.collect;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plan section 6.5 item 3: redacts typed, spoken and model text and drops chat lines. It runs on every line from
 * every source (appender, pre-attach read, fallback tail reader) before the scrubber.
 *
 * <p>The rules are field-level on the mods' own lines (R1 to R7, one rule per source site of the plan's table)
 * and a catch-all for quoted spans (R3). Only the length of a removed text survives. R8 drops vanilla chat lines.
 * The rules R1, R2, R4, R5, R6 and R7 recognise their own marker text and apply to any line; the catch-all R3 only
 * applies to the mods' own lines, so other mods' warnings keep their quotes.
 */
public final class TelemetryRedactor {

    /** One counter per rule; the names are the keys of {@link #counts()}. */
    public enum Rule {
        R1_PREVIEW, R2_TRANSCRIPT_LOST, R3_QUOTED_SPAN, R4_USER_MESSAGE, R5_COMPANION_MESSAGE, R6_RAW_MODEL_REPLY,
        R7_MODEL_ARGUMENTS, R8_CHAT_DROPPED
    }

    private static final String CHAT_COMPONENT = "net.minecraft.client.gui.components.ChatComponent";
    private static final String MINECRAFT_SERVER = "net.minecraft.server.MinecraftServer";

    private static final Pattern CLIENT_CHAT = Pattern.compile("^\\[[^\\]]*\\] \\[CHAT\\] ");
    private static final Pattern SERVER_CHAT = Pattern.compile("^(?:\\[Not Secure\\] )?<[^>]{1,40}> ");
    private static final Pattern SERVER_SAY = Pattern.compile("^\\[[^\\]]{1,40}\\] ");
    private static final Pattern COMPANION_CHAT = Pattern.compile(
            "^ALTO CLEF: (?:§[0-9a-fk-or])*<[^>\\n]{1,64}>(?:§[0-9a-fk-or])*\\s?(.*)$", Pattern.DOTALL);
    private static final Pattern SINGLE_QUOTED_FIELD = Pattern.compile(
            "(?i)\\b(message|msg|text|transcript|query|content|prompt|description)='(.*?)'(?=[,)\\]}]|$)",
            Pattern.DOTALL);

    private static final String PREVIEW = "preview=\"";
    private static final String PREVIEW_END_ANCHOR = "\"). If callByName is enabled";
    /** A preview is at most 120 characters plus an ellipsis (SttLogging.messagePreview). */
    private static final int PREVIEW_WINDOW = 124;
    private static final String TRANSCRIPT_LOST = "transcript lost: \"";
    private static final String CHAR_MSG = "onCharMsg/ msg=";
    private static final String CHAR_MSG_END = ", sender=";
    private static final String USER_MESSAGE = "User message event=";
    private static final String SEARCHING_SCHEMATIC = "Searching Schematic: ";
    private static final String ASDF_ARGS = "ASDF ARGS: ";

    private final AtomicLongArray counts = new AtomicLongArray(Rule.values().length);

    /** True when the (logger, message) pair is a vanilla chat line shape (rule R8 and appender rule 2). */
    public static boolean isChatLine(String logger, String message) {
        if (message == null) {
            return false;
        }
        if (logger == null) {
            return CLIENT_CHAT.matcher(message).find() || message.startsWith("[CHAT] ")
                    || SERVER_CHAT.matcher(message).find();
        }
        if (CHAT_COMPONENT.equals(logger)) {
            return message.startsWith("[CHAT] ") || CLIENT_CHAT.matcher(message).find();
        }
        if (MINECRAFT_SERVER.equals(logger)) {
            return SERVER_CHAT.matcher(message).find() || SERVER_SAY.matcher(message).find();
        }
        return false;
    }

    /**
     * Redact one message.
     *
     * @param logger  logger name, or {@code null} when the line layout has none
     * @param message the message (may contain line breaks)
     * @param modLine whether the line is one of the mods' own lines (enables the catch-all rules)
     * @return the redacted message, or {@code null} when the line is a chat line and must be dropped
     */
    public String redact(String logger, String message, boolean modLine) {
        if (message == null) {
            return "";
        }
        if (isChatLine(logger, message)) {
            counts.incrementAndGet(Rule.R8_CHAT_DROPPED.ordinal());
            return null;
        }
        String s = message;
        if (s.startsWith(USER_MESSAGE)) {
            counts.incrementAndGet(Rule.R4_USER_MESSAGE.ordinal());
            return USER_MESSAGE + "<redacted>";
        }
        if (s.startsWith(SEARCHING_SCHEMATIC)) {
            counts.incrementAndGet(Rule.R7_MODEL_ARGUMENTS.ordinal());
            return SEARCHING_SCHEMATIC + "<redacted>";
        }
        if (s.startsWith(ASDF_ARGS)) {
            counts.incrementAndGet(Rule.R7_MODEL_ARGUMENTS.ordinal());
            return ASDF_ARGS + "<redacted>";
        }
        if (s.startsWith("ALTO CLEF: ")) {
            Matcher m = COMPANION_CHAT.matcher(s);
            if (m.matches()) {
                counts.incrementAndGet(Rule.R5_COMPANION_MESSAGE.ordinal());
                return "ALTO CLEF: <companion-message len=" + m.group(1).length() + ">";
            }
        }
        s = redactPreview(s);
        s = redactTranscriptLost(s);
        s = redactCharMessage(s);
        s = redactRawModelReply(s);
        if (modLine) {
            s = redactSingleQuotedFields(s);
            s = redactQuotedSpans(s);
        }
        return s;
    }

    public void noteChatDropped() {
        counts.incrementAndGet(Rule.R8_CHAT_DROPPED.ordinal());
    }

    /** Snapshot of the per-rule counts, keys in lower case ({@code r1_preview}, ...). */
    public java.util.Map<String, Long> counts() {
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        for (Rule r : Rule.values()) {
            out.put(r.name().toLowerCase(Locale.ROOT), counts.get(r.ordinal()));
        }
        return out;
    }

    private String redactPreview(String s) {
        int from = 0;
        while (true) {
            int at = s.indexOf(PREVIEW, from);
            if (at < 0) {
                return s;
            }
            int start = at + PREVIEW.length();
            int end;
            int anchor = s.indexOf(PREVIEW_END_ANCHOR, start);
            if (anchor >= 0) {
                end = anchor;
            } else {
                end = lastClosingParenQuote(s, start, Math.min(s.length(), start + PREVIEW_WINDOW));
                if (end < 0) {
                    end = s.length();
                    int closing = s.lastIndexOf('"', end - 1);
                    if (closing >= start) {
                        end = closing;
                    }
                }
            }
            String replacement = PREVIEW.substring(0, PREVIEW.length() - 1) + "<redacted len=" + (end - start) + ">";
            int resume = end < s.length() && s.charAt(end) == '"' ? end + 1 : end;
            s = s.substring(0, at) + replacement + s.substring(resume);
            counts.incrementAndGet(Rule.R1_PREVIEW.ordinal());
            from = at + replacement.length();
        }
    }

    /** Index of the last {@code "} that is followed by {@code )} and sits in [start, limit]; -1 when none. */
    private static int lastClosingParenQuote(String s, int start, int limit) {
        int best = -1;
        for (int i = start; i < s.length() && i <= limit; i++) {
            if (s.charAt(i) == '"' && i + 1 < s.length() && s.charAt(i + 1) == ')') {
                best = i;
            }
        }
        return best;
    }

    private String redactTranscriptLost(String s) {
        int at = s.indexOf(TRANSCRIPT_LOST);
        if (at < 0) {
            return s;
        }
        int start = at + TRANSCRIPT_LOST.length();
        int closing = s.lastIndexOf('"');
        int end = closing >= start ? closing : s.length();
        counts.incrementAndGet(Rule.R2_TRANSCRIPT_LOST.ordinal());
        int resume = end < s.length() ? end + 1 : end;
        return s.substring(0, at) + "transcript lost: <redacted len=" + (end - start) + ">" + s.substring(resume);
    }

    private String redactCharMessage(String s) {
        int at = s.indexOf(CHAR_MSG);
        if (at < 0) {
            return s;
        }
        int start = at + CHAR_MSG.length();
        int end = s.lastIndexOf(CHAR_MSG_END);
        if (end < start) {
            end = s.length();
        }
        counts.incrementAndGet(Rule.R5_COMPANION_MESSAGE.ordinal());
        return s.substring(0, at) + "onCharMsg/ msg=<redacted len=" + (end - start) + ">" + s.substring(end);
    }

    private String redactRawModelReply(String s) {
        int at = s.indexOf("<<<");
        if (at < 0) {
            return s;
        }
        int start = at + 3;
        int end = s.lastIndexOf(">>>");
        if (end < start) {
            end = s.length();
        }
        counts.incrementAndGet(Rule.R6_RAW_MODEL_REPLY.ordinal());
        int resume = Math.min(s.length(), end + 3);
        return s.substring(0, at) + "<<<redacted len=" + (end - start) + ">>>" + s.substring(resume);
    }

    private String redactSingleQuotedFields(String s) {
        Matcher m = SINGLE_QUOTED_FIELD.matcher(s);
        if (!m.find()) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int last = 0;
        do {
            out.append(s, last, m.start()).append(m.group(1)).append("='<text len=").append(m.group(2).length())
                    .append(">'");
            last = m.end();
            counts.incrementAndGet(Rule.R3_QUOTED_SPAN.ordinal());
        } while (m.find());
        return out.append(s, last, s.length()).toString();
    }

    /** R3: every {@code "..."} span becomes {@code "<text len=n>"}; an unmatched opening quote runs to the end. */
    private String redactQuotedSpans(String s) {
        int open = s.indexOf('"');
        if (open < 0) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int last = 0;
        while (open >= 0) {
            int close = s.indexOf('"', open + 1);
            int end = close < 0 ? s.length() : close;
            if (end - open - 1 == 0 && close >= 0) {
                // An empty span carries no text.
                out.append(s, last, close + 1);
                last = close + 1;
                open = s.indexOf('"', last);
                continue;
            }
            out.append(s, last, open).append("\"<text len=").append(end - open - 1).append('>');
            if (close >= 0) {
                out.append('"');
            }
            counts.incrementAndGet(Rule.R3_QUOTED_SPAN.ordinal());
            last = close < 0 ? s.length() : close + 1;
            open = close < 0 ? -1 : s.indexOf('"', last);
        }
        return out.append(s, last, s.length()).toString();
    }
}
