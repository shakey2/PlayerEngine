package com.player2.playerengine.retrieval.locale;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Deterministic Unicode boundary normalizer/tokenizer for reviewed command-locale resources.
 *
 * <p>This class never detects a language and never transliterates text.  Accent/script folds are
 * explicit, lower-authority forms selected by a locale profile.</p>
 */
public final class UnicodeRetrievalTokenizer {
    public static final int MAX_TOKENS = 256;
    public static final int MAX_NGRAMS = 512;
    public static final int NGRAM_MIN_CODE_POINTS = 2;
    public static final int NGRAM_MAX_CODE_POINTS = 3;
    public static final int MAX_QUERY_CODE_POINTS = 512;
    public static final int MAX_QUERY_UTF8_BYTES = 2_048;

    private UnicodeRetrievalTokenizer() {}

    /**
     * Runtime key normalization: NFKC, root lowercase, whitespace collapse, and reviewed
     * apostrophe/hyphen canonicalization.  Bidi controls, hidden format characters, controls, and
     * unpaired surrogates are rejected before they can affect a collision key.
     */
    public static String normalize(String text) {
        requireSafeUnicode(text);
        String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        requireSafeUnicode(nfkc);
        StringBuilder result = new StringBuilder(nfkc.length());
        boolean[] pendingSpace = new boolean[1];
        nfkc.codePoints().forEach(cp -> {
            if (Character.isWhitespace(cp) || Character.getType(cp) == Character.SPACE_SEPARATOR) {
                pendingSpace[0] = true;
                return;
            }
            if (pendingSpace[0] && result.length() > 0) result.append(' ');
            pendingSpace[0] = false;
            result.appendCodePoint(canonicalPunctuation(cp));
        });
        while (result.length() > 0 && result.charAt(result.length() - 1) == ' ') {
            result.setLength(result.length() - 1);
        }
        return result.toString();
    }

    private static int canonicalPunctuation(int cp) {
        return switch (cp) {
            case '\u2018', '\u2019', '\u201B', '\u2032', '\u02BC', '\uFF07' -> '\'';
            case '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2212', '\uFE58', '\uFE63', '\uFF0D' -> '-';
            default -> cp;
        };
    }

    /** Accent-folded Latin alternate.  The primary NFC/NFKC spelling is always retained by callers. */
    public static String foldLatin(String text) {
        String normalized = normalize(text);
        String decomposed = Normalizer.normalize(normalized, Normalizer.Form.NFD);
        StringBuilder folded = new StringBuilder(decomposed.length());
        decomposed.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            if (type != Character.NON_SPACING_MARK && type != Character.COMBINING_SPACING_MARK
                    && type != Character.ENCLOSING_MARK) folded.appendCodePoint(cp);
        });
        return folded.toString();
    }

    public static List<String> tokenize(String text) { return analyze(text).tokens(); }

    public static Set<Character.UnicodeScript> scripts(String text) { return analyze(text).scripts(); }

    public static String scriptSet(String text) {
        return analyze(text).scriptSet();
    }

    /** One deterministic bounded analysis pass. */
    public static Tokenization analyze(String text) {
        String normalized = normalize(text);
        ArrayList<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        normalized.codePoints().forEach(cp -> {
            if (Character.isLetterOrDigit(cp)) current.appendCodePoint(cp);
            else if (current.length() > 0) {
                addBounded(tokens, current.toString(), MAX_TOKENS);
                current.setLength(0);
            }
        });
        if (current.length() > 0) addBounded(tokens, current.toString(), MAX_TOKENS);

        LinkedHashSet<String> foldedTokens = new LinkedHashSet<>();
        for (String token : tokens) {
            String folded = foldLatin(token);
            if (!folded.equals(token)) foldedTokens.add(folded);
        }

        LinkedHashSet<String> ngrams = new LinkedHashSet<>();
        for (String token : tokens) addNgrams(token, ngrams);
        if (tokens.size() == 1) addNgrams(tokens.get(0), ngrams);

        EnumSet<Character.UnicodeScript> scripts = EnumSet.noneOf(Character.UnicodeScript.class);
        normalized.codePoints().forEach(cp -> {
            if (Character.isLetterOrDigit(cp)) {
                Character.UnicodeScript script = Character.UnicodeScript.of(cp);
                if (script != Character.UnicodeScript.COMMON && script != Character.UnicodeScript.INHERITED) {
                    scripts.add(script);
                }
            }
        });
        if (scripts.isEmpty()) scripts.add(Character.UnicodeScript.COMMON);
        return new Tokenization(normalized, List.copyOf(tokens), List.copyOf(foldedTokens),
                List.copyOf(ngrams), Collections.unmodifiableSet(EnumSet.copyOf(scripts)));
    }

    /** Query entry point with the same bounded security contract used by resource validation. */
    public static Tokenization analyzeQuery(String text) {
        if (text == null || text.codePointCount(0, text.length()) > MAX_QUERY_CODE_POINTS
                || text.getBytes(StandardCharsets.UTF_8).length > MAX_QUERY_UTF8_BYTES) {
            throw new IllegalArgumentException("query exceeds tokenizer bounds");
        }
        return analyze(text);
    }

    public static void requireSafeUnicode(String text) {
        if (text == null) throw new IllegalArgumentException("text required");
        for (int index = 0; index < text.length(); index++) {
            char ch = text.charAt(index);
            if (Character.isHighSurrogate(ch)) {
                if (index + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(index + 1))) {
                    throw new IllegalArgumentException("unpaired surrogate");
                }
                index++;
                continue;
            }
            if (Character.isLowSurrogate(ch)) throw new IllegalArgumentException("unpaired surrogate");
            int cp = ch;
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT
                    || isBidiControl(cp)) throw new IllegalArgumentException("unsafe Unicode control");
        }
    }

    private static boolean isBidiControl(int cp) {
        return cp == 0x061C || (cp >= 0x202A && cp <= 0x202E) || (cp >= 0x2066 && cp <= 0x2069);
    }

    private static void addNgrams(String token, LinkedHashSet<String> output) {
        int[] codePoints = token.codePoints().toArray();
        for (int n = NGRAM_MIN_CODE_POINTS; n <= NGRAM_MAX_CODE_POINTS; n++) {
            if (codePoints.length < n) continue;
            for (int i = 0; i + n <= codePoints.length && output.size() < MAX_NGRAMS; i++) {
                StringBuilder value = new StringBuilder();
                for (int j = i; j < i + n; j++) value.appendCodePoint(codePoints[j]);
                output.add(value.toString());
            }
            if (output.size() >= MAX_NGRAMS) return;
        }
    }

    private static void addBounded(List<String> output, String value, int limit) {
        if (!value.isEmpty() && output.size() < limit) output.add(value);
    }

    public record Tokenization(String normalized, List<String> tokens, List<String> foldedTokens,
                               List<String> codePointNgrams, Set<Character.UnicodeScript> scripts) {
        public Tokenization {
            if (normalized == null || tokens == null || foldedTokens == null || codePointNgrams == null || scripts == null) {
                throw new IllegalArgumentException("tokenization fields required");
            }
            normalized = normalized;
            tokens = List.copyOf(tokens);
            foldedTokens = List.copyOf(foldedTokens);
            codePointNgrams = List.copyOf(codePointNgrams);
            scripts = scripts.isEmpty()
                    ? Collections.unmodifiableSet(EnumSet.of(Character.UnicodeScript.COMMON))
                    : Collections.unmodifiableSet(EnumSet.copyOf(scripts));
        }

        public boolean hasNonLatinScript() {
            for (Character.UnicodeScript script : scripts) {
                if (script != Character.UnicodeScript.LATIN && script != Character.UnicodeScript.COMMON) return true;
            }
            return false;
        }

        public String scriptSet() {
            ArrayList<String> names = new ArrayList<>();
            for (Character.UnicodeScript script : scripts) names.add(script.name());
            Collections.sort(names);
            return String.join(",", names);
        }
    }
}
