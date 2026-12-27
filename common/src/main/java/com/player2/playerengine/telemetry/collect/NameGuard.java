package com.player2.playerengine.telemetry.collect;

import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The other-player name boundary of one extraction (plan 6.5, ZAR-656 R3). Every text an extraction hands on (the log
 * extract's lines, exception messages, crash report text, a crash bundle's log member) passes through one guard, so a
 * name is never trusted to have been scrubbed when the line was first written:
 * <ul>
 *   <li>{@link #known}: the names of every player seen while the text was captured are replaced by {@code <player>}
 *       (whole word, any case) once more at extraction, so a name that arrived after its line was spooled is caught;</li>
 *   <li>{@link #unavailable}: those names are not known (the text was captured by an earlier run that ended without a
 *       clean finish, or it comes from a crash report), so only text that cannot name a player is kept: log line
 *       headers, exception types, stack frames, cut markers and the crash report's structural and system lines.
 *       A log line's message becomes the length-only {@link #withheld} marker (ZAR-673 T2); a crash report's free text
 *       and unlisted detail values become {@link #REMOVED}; an exception message is not kept.</li>
 * </ul>
 * Never written to disk; names are kept in memory only.
 */
public final class NameGuard {
    public static final String REMOVED = "<text removed>";
    /** Start of the withheld form of a log line's message (plan 6.5 style): {@code <text withheld len=n>}. */
    public static final String WITHHELD_PREFIX = "<text withheld len=";
    static final int MIN_NAME_LENGTH = 3;
    static final int MAX_NAMES = 256;
    private static final NameGuard UNAVAILABLE = new NameGuard(false, null);
    private static final NameGuard NONE_SEEN = new NameGuard(true, null);
    private static final String REPEAT_PREFIX = "[telemetry] repeated ";
    /** Crash report detail keys whose values are game or system facts, never a player's text (names unavailable). */
    private static final Set<String> CODE_VALUED_KEYS = Set.of("thread", "entity type", "entity id",
            "entity's exact location", "entity's block location", "entity's momentum", "entity's removed",
            "entity's passengers", "entity's vehicle", "level dimension", "level spawn location", "level time",
            "chunk stats", "server brand", "server type", "level weather", "level game mode", "tracked entity count",
            "block", "block location", "block type", "is modded", "type", "minecraft version", "minecraft version id",
            "operating system", "java version", "memory", "cpus", "suspected mods");

    private final boolean known;
    private final @Nullable Pattern names;

    private NameGuard(boolean known, @Nullable Pattern names) {
        this.known = known;
        this.names = names;
    }

    /** The names of the players seen while the text was captured (at least 3 characters each; at most 256). */
    public static NameGuard known(Collection<String> seen) {
        Set<String> kept = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (seen != null) {
            for (String n : seen) {
                if (n != null && n.length() >= MIN_NAME_LENGTH && kept.size() < MAX_NAMES) {
                    kept.add(n);
                }
            }
        }
        if (kept.isEmpty()) {
            return NONE_SEEN;
        }
        StringBuilder alternatives = new StringBuilder();
        for (String n : kept) {
            if (alternatives.length() > 0) {
                alternatives.append('|');
            }
            alternatives.append(Pattern.quote(n));
        }
        return new NameGuard(true, Pattern.compile("(?<![\\w])(?:" + alternatives + ")(?![\\w])",
                Pattern.CASE_INSENSITIVE));
    }

    /** The names are not known: conservative exclusion. */
    public static NameGuard unavailable() {
        return UNAVAILABLE;
    }

    /** The withheld form of a message of {@code length} characters: only its length is kept. */
    public static String withheld(int length) {
        return WITHHELD_PREFIX + Math.max(0, length) + ">";
    }

    /**
     * A code frame: a qualified method (also with a loader or module prefix such as {@code knot//},
     * {@code java.base/} or {@code TRANSFORMER/minecraft@1.21.1/}), then its source location in parentheses.
     */
    private static final Pattern CODE_FRAME =
            Pattern.compile("^\\s*at ([\\w$]+(?:[./]+[\\w$<>@+-]+)+\\([\\w$ .:%#!+-]*\\))");
    /** An exception line of the reduction: {@code Exception:} or {@code Caused by:} and a qualified class name. */
    private static final Pattern EXCEPTION_CLASS = Pattern.compile("^(?:Exception|Caused by): [\\w$]+(?:\\.[\\w$]+)+$");

    /**
     * The form a throwable line keeps when its text is withheld (ZAR-673 T2), or null: only an exception class or a
     * code frame (up to its closing parenthesis) stays. A line read from a log file that merely starts with
     * {@code at } or {@code Caused by: } (free text) is not code and is dropped.
     */
    public static @Nullable String codeLine(@Nullable String line) {
        if (line == null) {
            return null;
        }
        Matcher frame = CODE_FRAME.matcher(line);
        if (frame.find()) {
            return "    at " + frame.group(1);
        }
        String t = line.strip();
        return EXCEPTION_CLASS.matcher(t).matches() ? t : null;
    }

    /** True for a message that already is the withheld form (it is kept as it is, never measured again). */
    public static boolean isWithheld(@Nullable String text) {
        if (text == null || !text.startsWith(WITHHELD_PREFIX) || !text.endsWith(">")
                || text.length() <= WITHHELD_PREFIX.length() + 1) {
            return false;
        }
        for (int i = WITHHELD_PREFIX.length(); i < text.length() - 1; i++) {
            if (text.charAt(i) < '0' || text.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    public boolean namesKnown() {
        return known;
    }

    /** Replaces every known name by {@code <player>}; with names unavailable, the whole text is removed. */
    public String text(@Nullable String s) {
        if (s == null || s.isEmpty()) {
            return s == null ? "" : s;
        }
        if (!known) {
            return REMOVED;
        }
        Pattern p = names;
        if (p == null) {
            return s;
        }
        Matcher m = p.matcher(s);
        return m.find() ? m.replaceAll("<player>") : s;
    }

    /**
     * An exception message: names replaced; when the names are unavailable it is not kept (empty), except a message
     * that already is the withheld form (its type and frames stay).
     */
    public String value(@Nullable String v) {
        return known ? text(v) : isWithheld(v) ? v : "";
    }

    /**
     * One line of a log extract (live, pre-attach or recovered). Null drops the line: with the names
     * unavailable, a free-text continuation line has nothing that can be kept, and a header line keeps its time,
     * thread, level and logger with the message withheld ({@code <text withheld len=n>}).
     */
    public @Nullable String line(@Nullable String line) {
        if (line == null) {
            return null;
        }
        if (known) {
            return text(line);
        }
        if (line.startsWith(CutMarker.PREFIX)) {
            return line;
        }
        String t = line.strip();
        if (t.startsWith("at ") || t.startsWith("Exception: ") || t.startsWith("Caused by: ")) {
            return codeLine(line); // only a real class name or code frame stays (a text line that only looks so goes)
        }
        if (line.startsWith(REPEAT_PREFIX)) {
            int sep = line.indexOf(" : ");
            if (sep > 0) {
                String first = line(line.substring(sep + 3));
                return line.substring(0, sep + 3) + (first == null ? REMOVED : first);
            }
        }
        if (line.startsWith("[")) {
            int end = line.indexOf("]: ");
            if (end > 0) {
                String message = line.substring(end + 3);
                // time, thread, level and logger stay; the message keeps only its length
                return isWithheld(message) ? line : line.substring(0, end + 3) + withheld(message.length());
            }
        }
        return null;
    }

    /** True when {@link #line} changed {@code line} into the withheld form (counted in the summary's redacted_n). */
    public boolean withholds(@Nullable String line, @Nullable String kept) {
        return !known && line != null && kept != null && !kept.equals(line);
    }

    /**
     * A detail line of a crash report section ({@code Head}, {@code Affected level}): names replaced; with the names
     * unavailable only stack frames, headers and the values of code-valued keys stay.
     */
    public String crashDetail(String line) {
        if (known) {
            return text(line);
        }
        String t = line.strip();
        if (t.isEmpty() || t.startsWith("at ") || t.startsWith("...") || t.equals("Stacktrace:") || t.equals("Details:")
                || t.endsWith(": <redacted>")) {
            return line;
        }
        int colon = t.indexOf(": ");
        if (colon <= 0) {
            return leading(line) + REMOVED;
        }
        String key = t.substring(0, colon).strip();
        return CODE_VALUED_KEYS.contains(key.toLowerCase(Locale.ROOT)) ? line : leading(line) + key + ": " + REMOVED;
    }

    /** An exception header line of a crash report ({@code type: message}): the type stays, the message only when safe. */
    public String exceptionHeader(String line) {
        if (known) {
            return text(line);
        }
        String prefix = line.startsWith("Caused by:") ? "Caused by: " : "";
        String rest = prefix.isEmpty() ? line.strip() : line.substring("Caused by:".length()).strip();
        int colon = rest.indexOf(':');
        return prefix + (colon < 0 ? rest : rest.substring(0, colon).strip());
    }

    private static String leading(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == '\t' || line.charAt(i) == ' ')) {
            i++;
        }
        return line.substring(0, i);
    }
}
