package com.player2.playerengine.retrieval.locale;

import com.player2.playerengine.retrieval.CanonicalCommandContracts;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable, locale-scoped index built from one validated schema-v2 pack.
 *
 * <p>The index deliberately stores only reviewed phrase forms.  It never falls back to another
 * locale and it never derives a transliteration at lookup time.  The parser has already checked
 * command identity, normalization forms, and phrase collisions; this class repeats the identity
 * checks at the value boundary so hand-built fixtures cannot bypass the production gate.</p>
 */
public final class LocalizedAliasIndex {
    public static final int NORMALIZATION_VERSION = SupportedCommandLocales.NORMALIZATION_VERSION;
    public static final int MAX_INDEX_BYTES = 8 * 1024 * 1024;
    private static final int GENERIC_TOKEN_OWNER_CUTOFF = 5;

    private final String locale;
    private final String resourceVersion;
    private final String contentHash;
    private final CommandLocaleNormalizationProfiles.Profile profile;
    private final Map<String, RetrievalLocaleCatalog.V2CommandRow> commands;
    private final Map<String, List<String>> aliases;
    private final Map<String, List<String>> glosses;
    private final Map<String, List<String>> slots;
    private final Map<String, List<String>> phraseTokens;
    private final long estimatedBytes;

    private LocalizedAliasIndex(String locale,
                                String resourceVersion,
                                String contentHash,
                                CommandLocaleNormalizationProfiles.Profile profile,
                                 Map<String, RetrievalLocaleCatalog.V2CommandRow> commands,
                                 Map<String, List<String>> aliases,
                                 Map<String, List<String>> glosses,
                                 Map<String, List<String>> slots,
                                 Map<String, List<String>> phraseTokens,
                                 long estimatedBytes) {
        this.locale = locale;
        this.resourceVersion = resourceVersion;
        this.contentHash = contentHash;
        this.profile = profile;
        this.commands = Collections.unmodifiableMap(new LinkedHashMap<>(commands));
        this.aliases = immutablePostings(aliases);
        this.glosses = immutablePostings(glosses);
        this.slots = immutablePostings(slots);
        this.phraseTokens = immutableTokenizations(phraseTokens);
        this.estimatedBytes = estimatedBytes;
    }

    /** Builds an index and rejects a deterministic collision rather than choosing an owner. */
    public static LocalizedAliasIndex build(RetrievalLocaleCatalog.V2Catalog catalog) {
        if (catalog == null) throw new IllegalArgumentException("catalog required");
        String locale = SupportedCommandLocales.requireLocale(catalog.locale());
        if (!SupportedCommandLocales.isNonEnglish(locale)) {
            throw new IllegalArgumentException("localized index requires non-English locale");
        }
        CommandLocaleNormalizationProfiles.Profile profile = profileFor(locale);
        Map<String, RetrievalLocaleCatalog.V2CommandRow> rows = new LinkedHashMap<>();
        Map<String, List<String>> alias = new LinkedHashMap<>();
        Map<String, List<String>> gloss = new LinkedHashMap<>();
        Map<String, List<String>> slot = new LinkedHashMap<>();
        Map<String, String> owners = new HashMap<>();
        Map<String, List<String>> phraseTokens = new LinkedHashMap<>();

        catalog.commands().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            String commandId = entry.getKey();
            RetrievalLocaleCatalog.V2CommandRow row = entry.getValue();
            CanonicalCommandContracts.Intent intent = CanonicalCommandContracts.require(commandId);
            if (row.sourceIntentRevision() != intent.sourceIntentRevision()
                    || !row.canonicalContractHash().equals(intent.canonicalContractHash())) {
                throw new IllegalArgumentException("stale locale intent");
            }
            rows.put(commandId, row);
            row.aliases().forEach(phrase -> addPhrase(commandId, phrase, profile, alias, owners, phraseTokens));
            row.glosses().forEach(phrase -> addPhrase(commandId, phrase, profile, gloss, owners, phraseTokens));
            row.slots().forEach(value -> value.terms().forEach(phrase ->
                    addPhrase(commandId, phrase, profile, slot, owners, phraseTokens)));
        });
        long estimate = estimate(rows.size(), phraseTokens, alias, gloss, slot);
        if (estimate > MAX_INDEX_BYTES) throw new IllegalArgumentException("locale index exceeds heap cap");
        return new LocalizedAliasIndex(locale, catalog.resourceVersion(), catalog.contentHash(), profile,
                rows, alias, gloss, slot, phraseTokens, estimate);
    }

    private static void addPhrase(String commandId,
                                  RetrievalLocaleCatalog.V2Phrase phrase,
                                  CommandLocaleNormalizationProfiles.Profile profile,
                                  Map<String, List<String>> target,
                                  Map<String, String> owners,
                                  Map<String, List<String>> phraseTokens) {
        LinkedHashSet<String> forms = new LinkedHashSet<>();
        forms.add(profile.normalizePrimary(phrase.text()));
        forms.addAll(profile.derivedForms(phrase.text(), Set.copyOf(phrase.matchForms())));
        for (String form : forms) {
            if (form.isBlank()) continue;
            String previous = owners.putIfAbsent(form, commandId);
            if (previous != null && !previous.equals(commandId)) {
                throw new IllegalArgumentException("locale phrase collision");
            }
            List<String> ownersForLane = target.computeIfAbsent(form, ignored -> new ArrayList<>());
            if (!ownersForLane.contains(commandId)) ownersForLane.add(commandId);
            phraseTokens.computeIfAbsent(form, ignored -> List.copyOf(profile.tokenize(form)));
        }
    }

    private static CommandLocaleNormalizationProfiles.Profile profileFor(String locale) {
        return CommandLocaleNormalizationProfiles.all().values().stream()
                .filter(profile -> profile.locale().equals(locale))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("normalization profile missing"));
    }

    private static Map<String, List<String>> immutablePostings(Map<String, List<String>> source) {
        LinkedHashMap<String, List<String>> copy = new LinkedHashMap<>();
        source.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            ArrayList<String> ids = new ArrayList<>(new LinkedHashSet<>(entry.getValue()));
            ids.sort(String::compareTo);
            copy.put(entry.getKey(), List.copyOf(ids));
        });
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, List<String>> immutableTokenizations(Map<String, List<String>> source) {
        LinkedHashMap<String, List<String>> copy = new LinkedHashMap<>();
        source.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> copy.put(entry.getKey(), List.copyOf(entry.getValue())));
        return Collections.unmodifiableMap(copy);
    }

    private static long estimate(int commandCount,
                                 Map<String, List<String>> phraseTokens,
                                 Map<String, List<String>>... lanes) {
        long total = 256L;
        total = checkedAdd(total, checkedMultiply(128L, commandCount));
        for (Map.Entry<String, List<String>> entry : phraseTokens.entrySet()) {
            long codePoints = entry.getKey().codePointCount(0, entry.getKey().length());
            long stringCost = checkedAdd(64L, checkedAdd(checkedMultiply(2L, codePoints),
                    checkedMultiply(4L, entry.getValue().size())));
            total = checkedAdd(total, stringCost);
        }
        long postings = 0;
        for (Map<String, List<String>> lane : lanes) {
            for (List<String> ids : lane.values()) postings = checkedAdd(postings, ids.size());
        }
        total = checkedAdd(total, checkedMultiply(24L, postings));
        total = checkedAdd(total, checkedMultiply(16L, postings));
        return total;
    }

    private static long checkedAdd(long a, long b) { return Math.addExact(a, b); }
    private static long checkedMultiply(long a, long b) { return Math.multiplyExact(a, b); }

    public String locale() { return locale; }
    public String resourceVersion() { return resourceVersion; }
    public String contentHash() { return contentHash; }
    public String normalizationProfileId() { return profile.id(); }
    public int normalizationVersion() { return NORMALIZATION_VERSION; }
    public int commandCount() { return commands.size(); }
    public long estimatedBytes() { return estimatedBytes; }
    public Map<String, RetrievalLocaleCatalog.V2CommandRow> commands() { return commands; }
    public Set<String> coverageTokens() {
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        addCoverageTokens(tokens, aliases);
        addCoverageTokens(tokens, glosses);
        addCoverageTokens(tokens, slots);
        return Collections.unmodifiableSet(tokens);
    }

    /** Returns a unique alias owner, or empty when no alias or a collision is present. */
    public String exactAlias(String query) {
        String key = profile.normalizePrimary(query);
        List<String> ids = aliases.get(key);
        return ids != null && ids.size() == 1 ? ids.get(0) : null;
    }

    public PreparedQuery prepareQuery(String query) {
        String normalized = profile.normalizePrimary(query);
        Set<String> queryTokens = new LinkedHashSet<>(profile.tokenize(normalized));
        Set<String> distinctiveTokens = distinctiveQueryTokens(queryTokens);
        int knownQueryTokenCount = knownQueryTokenCount(queryTokens);
        Set<String> scoringTokens = distinctiveTokens.isEmpty()
                ? Set.copyOf(queryTokens) : Set.copyOf(distinctiveTokens);
        Map<String, Set<String>> aliasMatches = matchedScoringTokens(scoringTokens, aliases);
        Map<String, Set<String>> glossMatches = matchedScoringTokens(scoringTokens, glosses);
        Map<String, Set<String>> slotMatches = matchedScoringTokens(scoringTokens, slots);
        Map<String, Set<String>> allAliasMatches = matchedScoringTokens(queryTokens, aliases);
        Map<String, Set<String>> allGlossMatches = matchedScoringTokens(queryTokens, glosses);
        Set<String> exactAliasIds = Set.copyOf(aliases.getOrDefault(normalized, List.of()));
        Set<String> exactGlossIds = Set.copyOf(glosses.getOrDefault(normalized, List.of()));
        LinkedHashSet<String> exactIntentIds = new LinkedHashSet<>(exactAliasIds);
        exactIntentIds.addAll(exactGlossIds);
        Set<String> broadIntentEvidenceIds = broadIntentEvidenceIds(
                queryTokens.size(), allAliasMatches, allGlossMatches,
                aliasMatches, glossMatches);
        Set<String> rankingFilterIds = !exactIntentIds.isEmpty() ? Set.copyOf(exactIntentIds)
                : !broadIntentEvidenceIds.isEmpty() ? broadIntentEvidenceIds
                : strongEvidenceIds(distinctiveTokens, aliasMatches, glossMatches, slotMatches);
        Set<String> aliasEvidenceIds = aliasEvidenceIds(
                queryTokens.size(), distinctiveTokens.size(), knownQueryTokenCount, exactAliasIds,
                broadIntentEvidenceIds, rankingFilterIds,
                aliasMatches, glossMatches, slotMatches);
        return new PreparedQuery(this, normalized, queryTokens, distinctiveTokens, scoringTokens,
                rankingFilterIds, aliasEvidenceIds,
                glossEvidenceIds(queryTokens.size(), exactGlossIds, aliasEvidenceIds,
                        aliasMatches, glossMatches, slotMatches), aliasMatches, glossMatches, slotMatches);
    }

    /**
     * Candidate-owned support over the same analyzed intent tokens used by alias admission/ranking.
     * Generic filler and unseen item nouns do not dilute a distinctive action match. Shared parameter
     * vocabulary may support reviewed shorthand, but cannot defeat an admitted alias that owns at
     * least the same alias support plus independent support outside its parameters. Reviewed derived
     * forms use their indexed tokens.
     */
    public double admittedAliasTokenCoverage(PreparedQuery query, String commandId) {
        if (query.owner != this) throw new IllegalArgumentException("prepared query belongs to another index");
        if (query.scoringTokens.isEmpty()
                || (!query.rankingFilterIds.isEmpty() && !query.rankingFilterIds.contains(commandId))) return 0.0;
        return (double) query.admittedAliasSupport.getOrDefault(commandId, Set.of()).size()
                / query.scoringTokens.size();
    }

    /**
     * A complete reviewed slot phrase and the same alias support in slots of two distinct
     * commands together establish that a non-exact query supplies parameters without choosing an action.
     * Use the candidate's raw alias matches before admission; gloss and slot matches cannot
     * manufacture alias support. Unknown query tokens do not count as reviewed intent.
     */
    public boolean parameterOnlyEvidence(PreparedQuery query, String commandId) {
        if (query.owner != this) throw new IllegalArgumentException("prepared query belongs to another index");
        Set<String> known = query.recognizedScoringTokens;
        Set<String> alias = query.preAdmissionAliasMatches.getOrDefault(commandId, Set.of());
        if (known.isEmpty() || alias.isEmpty()) return false;
        boolean completeSlotPhrase = false;
        String firstSlotOwner = null;
        boolean secondSlotOwner = false;
        for (Map.Entry<String, List<String>> entry : slots.entrySet()) {
            List<String> phraseTokens = tokensFor(entry.getKey());
            if (phraseTokens.containsAll(known)) completeSlotPhrase = true;
            if (!phraseTokens.containsAll(alias)) continue;
            for (String owner : entry.getValue()) {
                if (firstSlotOwner == null) firstSlotOwner = owner;
                else if (!firstSlotOwner.equals(owner)) secondSlotOwner = true;
            }
        }
        return completeSlotPhrase && secondSlotOwner;
    }

    /**
     * A lone ranking word must also cover at least a third of one reviewed alias phrase.
     * Query-side coverage alone drops unknown object words and can rate one word from a long,
     * contextual farm alias as full support. Compact aliases such as "récupère la ressource"
     * deliberately leave the requested resource open, so their action word remains sufficient.
     * Measure raw phrase overlap, independently of query length and generic-token filtering.
     * A different alias can corroborate the candidate with at least two raw features of its own;
     * never pool features across phrases or let gloss/slot evidence manufacture phrase coverage.
     */
    public boolean singleTokenAliasFragment(PreparedQuery query, String commandId) {
        if (query.owner != this) throw new IllegalArgumentException("prepared query belongs to another index");
        Set<String> support = query.preAdmissionAliasMatches.getOrDefault(commandId, Set.of());
        if (support.size() != 1) return false;
        String token = support.iterator().next();
        for (Map.Entry<String, List<String>> entry : aliases.entrySet()) {
            if (!entry.getValue().contains(commandId)) continue;
            Set<String> phrase = new LinkedHashSet<>(tokensFor(entry.getKey()));
            // The segmented profile also indexes composite words; count its character evidence once.
            if (profile.chineseSegmentation()) phrase.removeIf(value ->
                    value.codePointCount(0, value.length()) != 1
                            || !Character.isLetterOrDigit(value.codePointAt(0)));
            if (phrase.isEmpty()) continue;
            boolean containsScoringToken = phrase.contains(token);
            int phraseSize = phrase.size();
            phrase.retainAll(query.queryTokens);
            if (!containsScoringToken && phrase.size() < 2) continue;
            if (phrase.size() * 3 >= phraseSize) return false;
        }
        return true;
    }

    public List<String> rankedAliases(String query, int limit) {
        return rankedAliases(prepareQuery(query), limit);
    }

    public List<String> rankedAliases(PreparedQuery query, int limit) {
        return ranked(aliases, query, limit);
    }

    public List<String> rankedGlosses(String query, int limit) {
        return rankedGlosses(prepareQuery(query), limit);
    }

    public List<String> rankedGlosses(PreparedQuery query, int limit) {
        return ranked(glosses, query, limit);
    }

    /** Slot evidence is filtered by already admitted intent/alias/gloss IDs by the caller. */
    public List<String> rankedSlots(String query, Set<String> admittedIds, int limit) {
        return rankedSlots(prepareQuery(query), admittedIds, limit);
    }

    public List<String> rankedSlots(PreparedQuery query, Set<String> admittedIds, int limit) {
        if (admittedIds == null || admittedIds.isEmpty()) return List.of();
        ArrayList<String> values = new ArrayList<>(ranked(slots, query, Integer.MAX_VALUE));
        values.removeIf(id -> !admittedIds.contains(id));
        return values.size() <= limit ? List.copyOf(values) : List.copyOf(values.subList(0, limit));
    }

    private List<String> ranked(Map<String, List<String>> postings, PreparedQuery query, int limit) {
        int bounded = Math.max(0, limit);
        if (bounded == 0) return List.of();
        if (query.owner != this) throw new IllegalArgumentException("prepared query belongs to another index");
        Map<String, Integer> scores = new HashMap<>();
        Map<String, Integer> coverageScores = new HashMap<>();
        for (Map.Entry<String, List<String>> entry : postings.entrySet()) {
            boolean exact = entry.getKey().equals(query.normalized);
            List<String> phraseTokens = tokensFor(entry.getKey());
            if (!exact && !query.distinctiveTokens.isEmpty()
                    && Collections.disjoint(phraseTokens, query.distinctiveTokens)) continue;
            int overlap = exact ? 1000 : 0;
            int coverage = exact ? 1000 : 0;
            for (String token : phraseTokens) {
                if (query.scoringTokens.contains(token)) {
                    overlap++;
                }
                if (query.queryTokens.contains(token)) coverage++;
            }
            if (overlap > 0) for (String id : entry.getValue()) {
                scores.merge(id, overlap, Integer::sum);
                coverageScores.merge(id, coverage, Integer::sum);
            }
        }
        if (postings == aliases) {
            scores.keySet().removeIf(id -> !query.aliasEvidenceIds.contains(id));
        } else if (postings == glosses) {
            scores.keySet().removeIf(id -> !query.glossEvidenceIds.contains(id));
        }
        if (postings != slots && !query.rankingFilterIds.isEmpty()) {
            scores.keySet().removeIf(id -> !query.rankingFilterIds.contains(id));
        }
        ArrayList<String> ids = new ArrayList<>(scores.keySet());
        // Generic tokens never originate a candidate or outrank a better distinctive match. They only
        // resolve a remaining distinctive-score tie in favor of the reviewed phrase with broader coverage.
        ids.sort(Comparator.<String>comparingInt(scores::get).reversed()
                .thenComparing(Comparator.<String>comparingInt(
                        id -> coverageScores.getOrDefault(id, 0)).reversed())
                .thenComparing(Comparator.naturalOrder()));
        return ids.size() <= bounded ? List.copyOf(ids) : List.copyOf(ids.subList(0, bounded));
    }

    private Set<String> distinctiveQueryTokens(Set<String> queryTokens) {
        Map<String, Set<String>> ownersByToken = new HashMap<>();
        collectTokenOwners(queryTokens, ownersByToken, aliases);
        collectTokenOwners(queryTokens, ownersByToken, glosses);
        collectTokenOwners(queryTokens, ownersByToken, slots);
        LinkedHashSet<String> distinctive = new LinkedHashSet<>();
        for (String token : queryTokens) {
            int ownerCount = ownersByToken.getOrDefault(token, Set.of()).size();
            if (ownerCount > 0 && ownerCount <= GENERIC_TOKEN_OWNER_CUTOFF) distinctive.add(token);
        }
        return distinctive;
    }

    private int knownQueryTokenCount(Set<String> queryTokens) {
        Map<String, Set<String>> ownersByToken = new HashMap<>();
        collectTokenOwners(queryTokens, ownersByToken, aliases);
        collectTokenOwners(queryTokens, ownersByToken, glosses);
        collectTokenOwners(queryTokens, ownersByToken, slots);
        int count = 0;
        for (String token : queryTokens) {
            if (!ownersByToken.getOrDefault(token, Set.of()).isEmpty()) count++;
        }
        return count;
    }

    @SafeVarargs
    private final Set<String> strongEvidenceIds(Set<String> distinctiveTokens,
                                                 Map<String, Set<String>>... laneMatches) {
        if (distinctiveTokens.isEmpty()) return Set.of();
        Map<String, Set<String>> matchedScoringTokens = new HashMap<>();
        for (Map<String, Set<String>> lane : laneMatches) {
            lane.forEach((id, tokens) -> matchedScoringTokens
                    .computeIfAbsent(id, ignored -> new LinkedHashSet<>()).addAll(tokens));
        }
        int strongestMatchedTokenCount = matchedScoringTokens.values().stream()
                .mapToInt(Set::size).max().orElse(0);
        if (strongestMatchedTokenCount < 3) return Set.of();
        int admissionFloor = Math.max(2, strongestMatchedTokenCount - 1);
        LinkedHashSet<String> strong = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : matchedScoringTokens.entrySet()) {
            if (entry.getValue().size() >= admissionFloor) strong.add(entry.getKey());
        }
        return Set.copyOf(strong);
    }

    private Map<String, Set<String>> matchedScoringTokens(Set<String> scoringTokens,
                                                          Map<String, List<String>> postings) {
        Map<String, Set<String>> matchedScoringTokens = new HashMap<>();
        for (Map.Entry<String, List<String>> entry : postings.entrySet()) {
            LinkedHashSet<String> matched = new LinkedHashSet<>(tokensFor(entry.getKey()));
            matched.retainAll(scoringTokens);
            if (matched.isEmpty()) continue;
            for (String id : entry.getValue()) {
                matchedScoringTokens.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).addAll(matched);
            }
        }
        return matchedScoringTokens;
    }

    private Set<String> broadIntentEvidenceIds(int queryTokenCount,
                                               Map<String, Set<String>> aliasMatches,
                                               Map<String, Set<String>> glossMatches,
                                               Map<String, Set<String>> scoringAliasMatches,
                                               Map<String, Set<String>> scoringGlossMatches) {
        if (queryTokenCount == 0) return Set.of();
        LinkedHashSet<String> admitted = new LinkedHashSet<>();
        aliasMatches.forEach((id, matched) -> {
            if (!scoringAliasMatches.containsKey(id) && !scoringGlossMatches.containsKey(id)) return;
            LinkedHashSet<String> intentMatches = new LinkedHashSet<>(matched);
            intentMatches.addAll(glossMatches.getOrDefault(id, Set.of()));
            if (intentMatches.size() >= 3
                    && intentMatches.size() * 5 >= queryTokenCount * 2) admitted.add(id);
        });
        return Set.copyOf(admitted);
    }

    private Set<String> aliasEvidenceIds(int queryTokenCount, int distinctiveTokenCount,
                                         int knownQueryTokenCount,
                                         Set<String> exactAliasIds,
                                         Set<String> broadIntentEvidenceIds,
                                         Set<String> rankingFilterIds,
                                         Map<String, Set<String>> aliasMatches,
                                         Map<String, Set<String>> glossMatches,
                                         Map<String, Set<String>> slotMatches) {
        LinkedHashSet<String> admitted = new LinkedHashSet<>(exactAliasIds);
        admitted.addAll(broadIntentEvidenceIds);
        aliasMatches.forEach((id, matched) -> {
            LinkedHashSet<String> exclusive = new LinkedHashSet<>(matched);
            exclusive.removeAll(glossMatches.getOrDefault(id, Set.of()));
            exclusive.removeAll(slotMatches.getOrDefault(id, Set.of()));
            if (!exclusive.isEmpty() && (queryTokenCount <= 2
                    || (distinctiveTokenCount == 1 && knownQueryTokenCount >= 2)
                    || rankingFilterIds.contains(id))) admitted.add(id);
        });
        return Set.copyOf(admitted);
    }

    private Set<String> glossEvidenceIds(int queryTokenCount, Set<String> exactGlossIds,
                                         Set<String> aliasEvidenceIds,
                                         Map<String, Set<String>> aliasMatches,
                                         Map<String, Set<String>> glossMatches,
                                         Map<String, Set<String>> slotMatches) {
        LinkedHashSet<String> admitted = new LinkedHashSet<>(exactGlossIds);
        glossMatches.forEach((id, matched) -> {
            if (aliasEvidenceIds.contains(id)) {
                admitted.add(id);
                return;
            }
            LinkedHashSet<String> exclusive = new LinkedHashSet<>(matched);
            exclusive.removeAll(aliasMatches.getOrDefault(id, Set.of()));
            exclusive.removeAll(slotMatches.getOrDefault(id, Set.of()));
            if (queryTokenCount == 1 && !exclusive.isEmpty()) admitted.add(id);
        });
        return Set.copyOf(admitted);
    }

    private void collectTokenOwners(Set<String> queryTokens,
                                    Map<String, Set<String>> ownersByToken,
                                    Map<String, List<String>> postings) {
        for (Map.Entry<String, List<String>> entry : postings.entrySet()) {
            for (String token : tokensFor(entry.getKey())) {
                if (queryTokens.contains(token)) {
                    ownersByToken.computeIfAbsent(token, ignored -> new LinkedHashSet<>())
                            .addAll(entry.getValue());
                }
            }
        }
    }

    private void addCoverageTokens(Set<String> target, Map<String, List<String>> postings) {
        for (String phrase : postings.keySet()) target.addAll(tokensFor(phrase));
    }

    private List<String> tokensFor(String phrase) {
        List<String> tokens = phraseTokens.get(phrase);
        if (tokens == null) throw new IllegalStateException("phrase tokenization missing");
        return tokens;
    }

    public static final class PreparedQuery {
        private final LocalizedAliasIndex owner;
        private final String normalized;
        private final Set<String> queryTokens;
        private final Set<String> distinctiveTokens;
        private final Set<String> scoringTokens;
        private final Set<String> rankingFilterIds;
        private final Set<String> aliasEvidenceIds;
        private final Set<String> glossEvidenceIds;
        private final Set<String> recognizedScoringTokens;
        private final Map<String, Set<String>> preAdmissionAliasMatches;
        private final Map<String, Set<String>> admittedAliasSupport;

        private PreparedQuery(LocalizedAliasIndex owner, String normalized, Set<String> queryTokens,
                               Set<String> distinctiveTokens, Set<String> scoringTokens,
                              Set<String> rankingFilterIds, Set<String> aliasEvidenceIds,
                              Set<String> glossEvidenceIds, Map<String, Set<String>> aliasMatches,
                              Map<String, Set<String>> glossMatches, Map<String, Set<String>> slotMatches) {
            this.owner = owner;
            this.normalized = normalized;
            this.queryTokens = Set.copyOf(queryTokens);
            this.distinctiveTokens = Set.copyOf(distinctiveTokens);
            this.scoringTokens = Set.copyOf(scoringTokens);
            // Exact and broadly covered intent evidence take precedence; otherwise a single shared word
            // cannot occupy every RRF lane when another row matches several distinctive query terms.
            this.rankingFilterIds = Set.copyOf(rankingFilterIds);
            this.aliasEvidenceIds = Set.copyOf(aliasEvidenceIds);
            this.glossEvidenceIds = Set.copyOf(glossEvidenceIds);
            LinkedHashSet<String> recognized = new LinkedHashSet<>();
            for (Map<String, Set<String>> lane : List.of(aliasMatches, glossMatches, slotMatches)) {
                lane.values().forEach(recognized::addAll);
            }
            this.recognizedScoringTokens = Set.copyOf(recognized);
            LinkedHashMap<String, Set<String>> rawAliases = new LinkedHashMap<>();
            aliasMatches.forEach((id, tokens) -> rawAliases.put(id, Set.copyOf(tokens)));
            this.preAdmissionAliasMatches = Map.copyOf(rawAliases);
            LinkedHashSet<String> independentAliasIds = new LinkedHashSet<>();
            for (String id : aliasEvidenceIds) {
                if (!rankingFilterIds.isEmpty() && !rankingFilterIds.contains(id)) continue;
                LinkedHashSet<String> independent = new LinkedHashSet<>(aliasMatches.getOrDefault(id, Set.of()));
                independent.removeAll(slotMatches.getOrDefault(id, Set.of()));
                if (!independent.isEmpty()) independentAliasIds.add(id);
            }
            Map<String, Set<String>> support = new LinkedHashMap<>();
            for (String id : aliasEvidenceIds) {
                LinkedHashSet<String> matched = new LinkedHashSet<>(aliasMatches.getOrDefault(id, Set.of()));
                // Keep the shortlist unchanged. A parameter-lane bonus cannot make shared context
                // confident against an admitted alias with at least the same matches and independent support.
                // Neither gloss-only nor learned evidence can originate that competing alias.
                if (!matched.isEmpty() && !independentAliasIds.contains(id)
                        && independentAliasIds.stream().anyMatch(other ->
                        aliasMatches.getOrDefault(other, Set.of()).containsAll(matched))) continue;
                matched.addAll(glossMatches.getOrDefault(id, Set.of()));
                support.put(id, Set.copyOf(matched));
            }
            this.admittedAliasSupport = Map.copyOf(support);
        }
    }

}
