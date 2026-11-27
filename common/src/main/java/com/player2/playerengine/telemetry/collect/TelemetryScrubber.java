package com.player2.playerengine.telemetry.collect;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Function;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plan section 6.5 item 2: the fixed, ordered list of regular expressions that removes keys, tokens, ids, names,
 * addresses, home paths, e-mail addresses and URL detail from every text line before it is written anywhere.
 * Each match is replaced by a placeholder and counted per rule (the counts go into the extract summary).
 *
 * <p>One scrubber belongs to one signed-in session. It is thread-safe: the counters are atomic and the
 * player-name pattern is swapped as an immutable value.
 */
public final class TelemetryScrubber {

    /** One counter per rule; the names are the keys of {@link #counts()}. */
    public enum Rule {
        SECRET, PLAYER_UUID, UUID, PLAYER, ADDRESS, LOCAL_API, HOME, OS_USER, EMAIL, URL
    }

    private static final int MIN_NAME_LENGTH = 3;
    private static final int MAX_NAMES = 256;

    private static final Pattern BEARER = Pattern.compile("(?i)Bearer\\s+\\S+");
    private static final Pattern ACCESS_TOKEN_ARG = Pattern.compile("--accessToken\\s+\\S+");
    private static final Pattern JWT = Pattern.compile("eyJ[\\w-]{8,}\\.[\\w-]{8,}\\.[\\w-]{8,}");
    private static final Pattern PH_KEY = Pattern.compile("ph[cx]_\\w+");
    private static final Pattern KEY_VALUE = Pattern.compile(
            "(?i)(access_?token|session_?id|api[_-]?key|secret|password|authorization|token)"
                    + "([\"']?\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|\\S+)");
    private static final Pattern HEX_RUN = Pattern.compile("(?<![0-9A-Za-z])[0-9a-fA-F]{40,}(?![0-9A-Za-z])");
    private static final Pattern BASE64_RUN = Pattern.compile(
            "(?<![A-Za-z0-9+/_=-])(?=[A-Za-z0-9+_-]*\\d)(?=[A-Za-z0-9+_-]*[A-Za-z])[A-Za-z0-9+_-]{40,}={0,2}");

    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+");

    private static final Pattern UUID_HYPHENATED = Pattern.compile(
            "(?<![0-9A-Za-z])[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?![0-9A-Za-z])");
    private static final Pattern UUID_PLAIN = Pattern.compile("(?<![0-9A-Za-z])[0-9a-fA-F]{32}(?![0-9A-Za-z])");

    private static final Pattern LOCAL_API = Pattern.compile(
            "(?i)(?:https?://)?(?:127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}|localhost|\\[::1\\]):\\d{1,5}");
    private static final Pattern CONNECTING_TO = Pattern.compile("(?i)(Connecting to)\\s+[^\\s,]+,\\s*\\d{1,5}");
    private static final Pattern URL = Pattern.compile(
            "(?i)\\b(https?|wss?)://(?:[^/\\s@\"'<>]*@)?([^/\\s:\"'<>?#]+)(?::\\d{1,5})?[^\\s\"'<>)\\]]*");

    private static final String OCTET = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern IPV4 = Pattern.compile(
            "(?<![\\w.+-])" + OCTET + "(?:\\." + OCTET + "){3}(?::\\d{1,5})?(?![\\w-])");
    private static final String H = "[0-9a-fA-F]{1,4}";
    private static final Pattern IPV6 = Pattern.compile(
            "(?<![\\w:.])(?:(?:" + H + ":){7}" + H + "|(?:" + H + ":){1,7}:|(?:" + H + ":){1,6}(?::" + H
                    + "){1,6}|:(?::" + H + "){1,7})(?![\\w:])");
    private static final Pattern HOST_PORT = Pattern.compile(
            "(?<![\\w.(/@-])(?:[A-Za-z0-9-]+\\.)+([A-Za-z]{2,}):\\d{2,5}(?![\\w-])");
    private static final Set<String> FILE_EXTENSIONS = Set.of("java", "kt", "scala", "groovy", "class", "json", "json5",
            "toml", "txt", "log", "cfg", "mixins", "xml", "yml", "yaml", "png", "ogg", "nbt", "dat", "jar", "properties");

    private static final Pattern WINDOWS_HOME = Pattern.compile(
            "[A-Za-z]:(?:\\\\{1,2}|/)Users(?:\\\\{1,2}|/)[^\\\\/\\s\"']+");
    private static final Pattern UNIX_HOME = Pattern.compile("(?<![\\w.])/(?:home|Users)/[^/\\s\"']+");

    private final String accountUuidHyphenated;
    private final String accountUuidPlain;
    private final Pattern osUserPattern;
    private final Pattern homeDirPattern;
    private final Pattern accountNamePattern;
    private final Set<String> seenNames = Collections.synchronizedSet(new TreeSet<>(String.CASE_INSENSITIVE_ORDER));
    private volatile Pattern namesPattern;
    private final AtomicLongArray counts = new AtomicLongArray(Rule.values().length);

    /**
     * @param accountUuid the signed-in account, or {@code null} (then only the generic UUID rule applies)
     * @param accountName the signed-in account name, or {@code null}
     * @param osUserName  the value of {@code user.name}, or {@code null}
     * @param homeDir     the value of {@code user.home}, or {@code null}
     */
    public TelemetryScrubber(UUID accountUuid, String accountName, String osUserName, String homeDir) {
        this.accountUuidHyphenated = accountUuid == null ? null : accountUuid.toString().toLowerCase(Locale.ROOT);
        this.accountUuidPlain = accountUuid == null ? null
                : accountUuid.toString().replace("-", "").toLowerCase(Locale.ROOT);
        this.osUserPattern = wholeWord(osUserName);
        this.homeDirPattern = homeDir == null || homeDir.length() < 4 ? null
                : Pattern.compile(Pattern.quote(homeDir), Pattern.CASE_INSENSITIVE);
        this.accountNamePattern = wholeWord(accountName);
    }

    /** A scrubber for tests and for callers that know no account facts. */
    public static TelemetryScrubber generic() {
        return new TelemetryScrubber(null, null, null, null);
    }

    /** Names of players seen this session (join events). Whole-word, case-insensitive, at least 3 characters. */
    public void addPlayerName(String name) {
        if (name == null || name.length() < MIN_NAME_LENGTH || seenNames.size() >= MAX_NAMES) {
            return;
        }
        synchronized (seenNames) {
            if (!seenNames.add(name)) {
                return;
            }
            StringBuilder alternatives = new StringBuilder();
            for (String n : seenNames) {
                if (alternatives.length() > 0) {
                    alternatives.append('|');
                }
                alternatives.append(Pattern.quote(n));
            }
            namesPattern = Pattern.compile("(?<![\\w])(?:" + alternatives + ")(?![\\w])", Pattern.CASE_INSENSITIVE);
        }
    }

    public String scrub(String line) {
        return scrub(line, false);
    }

    /**
     * True for a reduced throwable line that is plain code: only identifier characters, dots, $, brackets and a
     * file:line location, with no long alphanumeric run. Such lines cannot carry a private value, so the regular
     * expressions are skipped for them (a K2 event can have 160 of them).
     */
    public static boolean isPlainCode(String line) {
        int run = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            boolean alnum = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_'
                    || c == '$';
            if (alnum) {
                if (++run > 40) {
                    return false;
                }
                continue;
            }
            run = 0;
            if (c != '.' && c != ' ' && c != '(' && c != ')' && c != ':' && c != '/' && c != '<' && c != '>' && c != '-') {
                return false;
            }
        }
        return true;
    }

    /**
     * Scrub a mod-list entry: every rule except the address rules, so that four-part mod versions
     * (for example {@code 1.0.0.5}) are not mistaken for IPv4 addresses.
     */
    public String scrubModListEntry(String line) {
        return scrub(line, true);
    }

    private String scrub(String line, boolean skipAddresses) {
        if (line == null || line.isEmpty()) {
            return line;
        }
        String s = line;
        s = replace(s, BEARER, "<secret>", Rule.SECRET);
        s = replace(s, ACCESS_TOKEN_ARG, "<secret>", Rule.SECRET);
        s = replace(s, JWT, "<secret>", Rule.SECRET);
        s = replace(s, PH_KEY, "<secret>", Rule.SECRET);
        s = replaceMatches(s, KEY_VALUE, m -> m.group(1) + m.group(2) + "<secret>", Rule.SECRET);
        s = replace(s, HEX_RUN, "<secret>", Rule.SECRET);
        s = replace(s, BASE64_RUN, "<secret>", Rule.SECRET);

        s = replace(s, LOCAL_API, "<local-api>", Rule.LOCAL_API);
        s = replaceMatches(s, CONNECTING_TO, m -> m.group(1) + " <address>", Rule.ADDRESS);
        s = replaceMatches(s, URL, TelemetryScrubber::reduceUrl, Rule.URL);

        s = replace(s, EMAIL, "<email>", Rule.EMAIL);

        s = scrubUuids(s, UUID_HYPHENATED);
        s = scrubUuids(s, UUID_PLAIN);

        if (!skipAddresses) {
            s = replace(s, IPV4, "<address>", Rule.ADDRESS);
            s = replace(s, IPV6, "<address>", Rule.ADDRESS);
            s = replaceMatches(s, HOST_PORT,
                    m -> FILE_EXTENSIONS.contains(m.group(1).toLowerCase(Locale.ROOT)) ? m.group() : "<address>",
                    Rule.ADDRESS);
        }

        s = replace(s, WINDOWS_HOME, "<home>", Rule.HOME);
        s = replace(s, UNIX_HOME, "<home>", Rule.HOME);
        if (homeDirPattern != null) {
            s = replace(s, homeDirPattern, "<home>", Rule.HOME);
        }
        if (osUserPattern != null) {
            s = replace(s, osUserPattern, "<os-user>", Rule.OS_USER);
        }
        if (accountNamePattern != null) {
            s = replace(s, accountNamePattern, "<player>", Rule.PLAYER);
        }
        Pattern names = namesPattern;
        if (names != null) {
            s = replace(s, names, "<player>", Rule.PLAYER);
        }
        return s;
    }

    /** Snapshot of the per-rule counts, keys in lower case ({@code secret}, {@code player_uuid}, ...). */
    public Map<String, Long> counts() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (Rule r : Rule.values()) {
            out.put(r.name().toLowerCase(Locale.ROOT), counts.get(r.ordinal()));
        }
        return out;
    }

    public long total() {
        long t = 0;
        for (int i = 0; i < counts.length(); i++) {
            t += counts.get(i);
        }
        return t;
    }

    private boolean isAccountUuid(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        return t.equals(accountUuidHyphenated) || t.equals(accountUuidPlain);
    }

    private String scrubUuids(String s, Pattern p) {
        Matcher m = p.matcher(s);
        if (!m.find()) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int last = 0;
        do {
            boolean account = isAccountUuid(m.group());
            out.append(s, last, m.start()).append(account ? "<player-uuid>" : "<uuid>");
            counts.incrementAndGet((account ? Rule.PLAYER_UUID : Rule.UUID).ordinal());
            last = m.end();
        } while (m.find());
        return out.append(s, last, s.length()).toString();
    }

    private static String reduceUrl(MatchResult m) {
        String scheme = m.group(1).toLowerCase(Locale.ROOT);
        String host = m.group(2);
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.equals("player2.game") || lower.endsWith(".player2.game")) {
            return "https://player2.game/\u2026";
        }
        return scheme + "://" + host + "/\u2026";
    }

    private static Pattern wholeWord(String word) {
        if (word == null || word.length() < MIN_NAME_LENGTH) {
            return null;
        }
        return Pattern.compile("(?<![\\w])" + Pattern.quote(word) + "(?![\\w])", Pattern.CASE_INSENSITIVE);
    }

    private String replace(String s, Pattern p, String replacement, Rule rule) {
        Matcher m = p.matcher(s);
        if (!m.find()) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int last = 0;
        int n = 0;
        do {
            out.append(s, last, m.start()).append(replacement);
            last = m.end();
            n++;
        } while (m.find());
        out.append(s, last, s.length());
        if (rule != null) {
            counts.addAndGet(rule.ordinal(), n);
        }
        return out.toString();
    }

    private String replaceMatches(String s, Pattern p, Function<MatchResult, String> fn, Rule rule) {
        Matcher m = p.matcher(s);
        if (!m.find()) {
            return s;
        }
        StringBuilder out = new StringBuilder(s.length());
        int last = 0;
        int n = 0;
        do {
            String replacement = fn.apply(m.toMatchResult());
            out.append(s, last, m.start()).append(replacement);
            last = m.end();
            if (!replacement.equals(m.group())) {
                n++;
            }
        } while (m.find());
        out.append(s, last, s.length());
        if (rule != null) {
            counts.addAndGet(rule.ordinal(), n);
        }
        return out.toString();
    }
}
