package com.player2.playerengine.retrieval.learning;

import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import com.player2.playerengine.retrieval.locale.CommandLocaleNormalizationProfiles;
import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;
import com.player2.playerengine.retrieval.locale.UnicodeRetrievalTokenizer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Immutable, owner/locale-scoped learned alias lane. */
public final class LearnedAliasIndex {
    public static final int MAX_INDEX_BYTES = 2 * 1024 * 1024;

    private final UUID ownerUuid;
    private final String locale;
    private final long revision;
    private final Map<String, List<String>> postings;
    private final long estimatedBytes;

    private LearnedAliasIndex(UUID ownerUuid, String locale, long revision,
                              Map<String, List<String>> postings, long estimatedBytes) {
        this.ownerUuid = ownerUuid;
        this.locale = locale;
        this.revision = revision;
        this.postings = immutable(postings);
        this.estimatedBytes = estimatedBytes;
    }

    public static LearnedAliasIndex empty(UUID ownerUuid, String locale, long revision) {
        return create(ownerUuid, locale, revision, List.of());
    }

    public static LearnedAliasIndex create(UUID ownerUuid, String locale, long revision,
                                           List<Entry> entries) {
        if (ownerUuid == null || revision < 0) throw new IllegalArgumentException("learned identity required");
        String normalizedLocale = SupportedCommandLocales.requireLocale(locale);
        if (!SupportedCommandLocales.isSupported(normalizedLocale)) {
            throw new IllegalArgumentException("learned aliases require a supported locale");
        }
        CommandLocaleNormalizationProfiles.Profile profile = profileFor(normalizedLocale);
        Map<String, List<String>> postings = new LinkedHashMap<>();
        if (entries != null) {
            for (Entry entry : entries) {
                if (entry == null || !ownerUuid.equals(entry.ownerUuid())
                        || !normalizedLocale.equals(entry.locale()) || !CanonicalCommandContracts.isRetrievable(entry.toolId())) {
                    throw new IllegalArgumentException("learned entry identity mismatch");
                }
                for (String phrase : entry.phrases()) {
                    UnicodeRetrievalTokenizer.requireSafeUnicode(phrase);
                    String key = profile.normalizePrimary(phrase);
                    if (key.isBlank()) continue;
                    List<String> ids = postings.computeIfAbsent(key, ignored -> new ArrayList<>());
                    if (!ids.contains(entry.toolId())) ids.add(entry.toolId());
                }
            }
        }
        long estimate = estimate(postings);
        if (estimate > MAX_INDEX_BYTES) throw new IllegalArgumentException("learned index exceeds heap cap");
        return new LearnedAliasIndex(ownerUuid, normalizedLocale, revision, postings, estimate);
    }

    private static CommandLocaleNormalizationProfiles.Profile profileFor(String locale) {
        return CommandLocaleNormalizationProfiles.all().values().stream()
                .filter(profile -> profile.locale().equals(locale)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("normalization profile missing"));
    }

    private static Map<String, List<String>> immutable(Map<String, List<String>> source) {
        LinkedHashMap<String, List<String>> copy = new LinkedHashMap<>();
        source.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            ArrayList<String> ids = new ArrayList<>(new LinkedHashSet<>(entry.getValue()));
            ids.sort(String::compareTo);
            copy.put(entry.getKey(), List.copyOf(ids));
        });
        return Collections.unmodifiableMap(copy);
    }

    private static long estimate(Map<String, List<String>> postings) {
        long total = 256;
        for (Map.Entry<String, List<String>> entry : postings.entrySet()) {
            int cp = entry.getKey().codePointCount(0, entry.getKey().length());
            int tokens = UnicodeRetrievalTokenizer.tokenize(entry.getKey()).size();
            total = Math.addExact(total, Math.addExact(64L + 2L * cp + 4L * tokens,
                    Math.addExact(24L * entry.getValue().size(), 16L * entry.getValue().size())));
        }
        return total;
    }

    public UUID ownerUuid() { return ownerUuid; }
    public String locale() { return locale; }
    public long revision() { return revision; }
    public long estimatedBytes() { return estimatedBytes; }
    public int postingCount() { return postings.values().stream().mapToInt(List::size).sum(); }

    /** Learned text is deliberately exposed only as weak lane ranks. */
    public List<String> ranked(String query, int limit) {
        if (limit <= 0) return List.of();
        CommandLocaleNormalizationProfiles.Profile profile = profileFor(locale);
        String normalized = profile.normalizePrimary(query);
        Set<String> tokens = new LinkedHashSet<>(profile.tokenize(normalized));
        Map<String, Integer> scores = new HashMap<>();
        for (Map.Entry<String, List<String>> entry : postings.entrySet()) {
            int score = entry.getKey().equals(normalized) ? 100 : 0;
            for (String token : profile.tokenize(entry.getKey())) if (tokens.contains(token)) score++;
            if (score > 0) for (String id : entry.getValue()) scores.merge(id, score, Integer::sum);
        }
        ArrayList<String> ids = new ArrayList<>(scores.keySet());
        ids.sort(Comparator.<String>comparingInt(scores::get).reversed().thenComparing(Comparator.naturalOrder()));
        return ids.size() <= limit ? List.copyOf(ids) : List.copyOf(ids.subList(0, limit));
    }

    public record Entry(UUID ownerUuid, String locale, String toolId, List<String> phrases) {
        public Entry {
            if (ownerUuid == null || locale == null || toolId == null || phrases == null
                    || !SupportedCommandLocales.isSupported(locale) || !CanonicalCommandContracts.isRetrievable(toolId)) {
                throw new IllegalArgumentException("invalid learned alias entry");
            }
            locale = SupportedCommandLocales.requireLocale(locale);
            phrases = List.copyOf(phrases);
        }
    }
}
