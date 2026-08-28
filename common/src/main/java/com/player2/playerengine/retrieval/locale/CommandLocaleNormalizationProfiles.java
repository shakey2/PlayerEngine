package com.player2.playerengine.retrieval.locale;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Code-owned, versioned normalization profiles referenced by schema-v2 manifests. */
public final class CommandLocaleNormalizationProfiles {
    public static final String LATIN_DIACRITIC_FOLD = "LATIN_DIACRITIC_FOLD";
    public static final String GERMAN_ASCII_EQUIVALENT = "GERMAN_ASCII_EQUIVALENT";
    public static final String RU_YO_EQUIVALENT = "RU_YO_EQUIVALENT";
    public static final String ARABIC_ORNAMENTAL_FOLD = "ARABIC_ORNAMENTAL_FOLD";

    private static final Map<String, Profile> PROFILES;

    static {
        LinkedHashMap<String, Profile> profiles = new LinkedHashMap<>();
        profiles.put("fr_fr.v1", new Profile("fr_fr.v1", "fr_fr", Set.of(LATIN_DIACRITIC_FOLD), false));
        profiles.put("es_es.v1", new Profile("es_es.v1", "es_es", Set.of(LATIN_DIACRITIC_FOLD), false));
        profiles.put("de_de.v1", new Profile("de_de.v1", "de_de",
                Set.of(LATIN_DIACRITIC_FOLD, GERMAN_ASCII_EQUIVALENT), false));
        profiles.put("ru_ru.v1", new Profile("ru_ru.v1", "ru_ru", Set.of(RU_YO_EQUIVALENT), false));
        profiles.put("zh_cn.v1", new Profile("zh_cn.v1", "zh_cn", Set.of(), true));
        profiles.put("ar_sa.v1", new Profile("ar_sa.v1", "ar_sa", Set.of(ARABIC_ORNAMENTAL_FOLD), false));
        profiles.put("en_us.v1", new Profile("en_us.v1", "en_us", Set.of(), false));
        PROFILES = Collections.unmodifiableMap(profiles);
    }

    private CommandLocaleNormalizationProfiles() {}

    public static Map<String, Profile> all() { return PROFILES; }

    public static Profile require(String profileId) {
        Profile profile = PROFILES.get(profileId);
        if (profile == null) throw new IllegalArgumentException("unknown normalization profile");
        return profile;
    }

    public static Profile requireForLocale(String locale, String profileId) {
        Profile profile = require(profileId);
        if (!profile.locale().equals(SupportedCommandLocales.requireLocale(locale))) {
            throw new IllegalArgumentException("normalization profile locale mismatch");
        }
        return profile;
    }

    /** Stable positive/negative vectors consumed by contract self-tests and later runtime gates. */
    public static List<NormalizationVector> vectors() {
        return List.of(
                new NormalizationVector("whitespace-collapse", "  Place\u00a0the   sign ", "place the sign", List.of(), true),
                new NormalizationVector("apostrophe-canonicalization", "l\u2019objet", "l'objet", List.of(), true),
                new NormalizationVector("hyphen-canonicalization", "suis\u2013moi", "suis-moi", List.of(), true),
                new NormalizationVector("french-accent-fold", "récupère", "récupère", List.of("recupere"), true),
                new NormalizationVector("german-umlaut-fold", "fülle", "fülle", List.of("fulle"), true),
                new NormalizationVector("german-sharp-s-reviewed", "Straße", "straße", List.of("strasse"), true),
                new NormalizationVector("russian-yo-reviewed", "пойдём", "пойдём", List.of("пойдем"), true),
                new NormalizationVector("arabic-ornamental-mark", "مَرْحَبًا", "مَرْحَبًا", List.of("مرحبا"), true),
                new NormalizationVector("security-bidi-control", "ضع\u202E", "", List.of(), false),
                new NormalizationVector("security-zero-width", "ضع\u200B", "", List.of(), false),
                new NormalizationVector("security-unpaired-surrogate", "bad\uD800", "", List.of(), false)
        );
    }

    public record Profile(String id, String locale, Set<String> allowedMatchForms, boolean chineseSegmentation) {
        public Profile {
            if (id == null || locale == null || !id.endsWith(".v1")
                    || !SupportedCommandLocales.isSupported(locale)
                    || allowedMatchForms == null) throw new IllegalArgumentException("invalid normalization profile");
            LinkedHashSet<String> forms = new LinkedHashSet<>(allowedMatchForms);
            if (!Set.of(LATIN_DIACRITIC_FOLD, GERMAN_ASCII_EQUIVALENT,
                    RU_YO_EQUIVALENT, ARABIC_ORNAMENTAL_FOLD).containsAll(forms)) {
                throw new IllegalArgumentException("unknown normalization match form");
            }
            allowedMatchForms = Collections.unmodifiableSet(forms);
        }

        public String normalizePrimary(String text) {
            return UnicodeRetrievalTokenizer.normalize(text);
        }

        /** Returns only reviewed lower-authority forms, never a generic transliteration. */
        public List<String> derivedForms(String text) {
            return derivedForms(text, allowedMatchForms);
        }

        /** Returns only the explicitly opted-in forms for one phrase. */
        public List<String> derivedForms(String text, Set<String> requestedForms) {
            String primary = normalizePrimary(text);
            LinkedHashSet<String> forms = new LinkedHashSet<>();
            if (requestedForms == null) throw new IllegalArgumentException("requested match forms required");
            for (String requested : requestedForms) {
                if ("PRIMARY".equals(requested)) continue;
                if (!allowedMatchForms.contains(requested)) {
                    throw new IllegalArgumentException("match form is not allowed by profile");
                }
                String derived = switch (requested) {
                    case LATIN_DIACRITIC_FOLD -> UnicodeRetrievalTokenizer.foldLatin(primary);
                    case GERMAN_ASCII_EQUIVALENT -> primary.replace("ß", "ss").replace("ẞ", "ss");
                    case RU_YO_EQUIVALENT -> primary.replace('ё', 'е').replace('Ё', 'Е');
                    case ARABIC_ORNAMENTAL_FOLD -> stripArabicMarks(primary);
                    default -> throw new IllegalArgumentException("unknown match form");
                };
                if (!derived.equals(primary)) forms.add(derived);
            }
            return List.copyOf(forms);
        }

        public boolean allowsMatchForm(String matchForm) {
            return "PRIMARY".equals(matchForm) || allowedMatchForms.contains(matchForm);
        }

        public List<String> tokenize(String text) {
            UnicodeRetrievalTokenizer.Tokenization analyzed = UnicodeRetrievalTokenizer.analyze(text);
            if (!chineseSegmentation) return analyzed.tokens();
            ArrayList<String> result = new ArrayList<>(analyzed.tokens());
            String primary = analyzed.normalized();
            int[] cps = primary.codePoints().toArray();
            for (int cp : cps) result.add(new String(Character.toChars(cp)));
            return List.copyOf(result);
        }

        private static String stripArabicMarks(String value) {
            StringBuilder result = new StringBuilder(value.length());
            value.codePoints().forEach(cp -> {
                int type = Character.getType(cp);
                if (type != Character.NON_SPACING_MARK && type != Character.COMBINING_SPACING_MARK
                        && type != Character.ENCLOSING_MARK) result.appendCodePoint(cp);
            });
            return result.toString();
        }
    }

    public record NormalizationVector(String id, String input, String expectedPrimary,
                                      List<String> expectedDerivedForms, boolean accepted) {
        public NormalizationVector {
            if (id == null || id.isBlank() || input == null || expectedPrimary == null || expectedDerivedForms == null) {
                throw new IllegalArgumentException("invalid normalization vector");
            }
            expectedDerivedForms = List.copyOf(expectedDerivedForms);
        }
    }
}
