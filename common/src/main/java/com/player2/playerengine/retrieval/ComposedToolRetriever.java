package com.player2.playerengine.retrieval;

import com.player2.playerengine.retrieval.learning.LearnedAliasIndex;
import com.player2.playerengine.retrieval.locale.LocalizedAliasIndex;
import com.player2.playerengine.retrieval.locale.CommandLocaleNormalizationProfiles;
import com.player2.playerengine.retrieval.locale.SupportedCommandLocales;
import com.player2.playerengine.retrieval.locale.UnicodeRetrievalTokenizer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Source-aware production composition of canonical, curated, and owner/locale learned retrieval.
 */
public final class ComposedToolRetriever implements ToolRetrievalService {
    public static final double RRF_K = 60.0;
    public static final double GLOSS_WEIGHT = 0.60;
    public static final double SLOT_WEIGHT = 0.25;
    public static final double LEARNED_WEIGHT = 0.20;
    private static final int CANDIDATE_MULTIPLIER = 3;

    private final ToolRetriever english;
    private final LocalizedAliasIndex curated;
    private final LearnedAliasIndex learned;
    private final RetrievalTurnCoordinator turn;
    private volatile RetrievalTurnSnapshot snapshot;

    public ComposedToolRetriever(ToolRetriever english, LocalizedAliasIndex curated,
                                 LearnedAliasIndex learned, RetrievalTurnSnapshot snapshot) {
        this(english, curated, learned, snapshot, null);
    }

    public ComposedToolRetriever(ToolRetriever english, LocalizedAliasIndex curated,
                                 LearnedAliasIndex learned, RetrievalTurnSnapshot snapshot,
                                 RetrievalTurnCoordinator turn) {
        if (english == null) throw new IllegalArgumentException("canonical retriever required");
        this.english = english;
        this.curated = curated;
        this.learned = learned;
        this.turn = turn;
        this.snapshot = snapshot;
        if (curated != null && snapshot != null && !curated.locale().equals(snapshot.activeRetrievalLocale())) {
            throw new IllegalArgumentException("curated locale does not match turn snapshot");
        }
        if (learned != null && snapshot != null && (!learned.locale().equals(snapshot.activeRetrievalLocale())
                || !learned.ownerUuid().equals(snapshot.ownerUuid()))) {
            throw new IllegalArgumentException("learned lane does not match turn snapshot");
        }
        if (curated == null && snapshot != null && snapshot.isAvailableLocalizedPack()) {
            transitionToEnglishFallback(RetrievalFailureReason.PACK_UNAVAILABLE.code());
        }
    }

    public ToolRetriever englishRetriever() { return english; }
    public LocalizedAliasIndex curatedIndex() { return curated; }
    public LearnedAliasIndex learnedIndex() { return learned; }
    public RetrievalTurnSnapshot snapshot() { return turn == null ? snapshot : turn.snapshot(); }

    @Override
    public RetrievalTurnSnapshot effectiveSnapshot() { return snapshot(); }

    @Override
    public List<RetrievalHit> retrieve(String goal, int topK) {
        return retrieveWithConfidence(goal, topK, null, RetrievalConfidenceThresholds.defaults()).hits();
    }

    @Override
    public List<RetrievalHit> retrieve(String goal, int topK, Set<String> categoryFilter) {
        return retrieveWithConfidence(goal, topK, categoryFilter, RetrievalConfidenceThresholds.defaults()).hits();
    }

    @Override
    public RetrievalResult retrieveWithConfidence(String goal, int topK, Set<String> categoryFilter,
                                                  RetrievalConfidenceThresholds thresholds) {
        return retrieveWithConfidence(goal, topK, categoryFilter, thresholds, snapshot);
    }

    @Override
    public RetrievalResult retrieveWithConfidence(String goal, int topK, Set<String> categoryFilter,
                                                  RetrievalConfidenceThresholds thresholds,
                                                  RetrievalTurnSnapshot requestedSnapshot) {
        RetrievalConfidenceThresholds effectiveThresholds = thresholds == null
                ? RetrievalConfidenceThresholds.defaults() : thresholds;
        if (topK <= 0) return new RetrievalResult(List.of(), emptyConfidence(effectiveThresholds));
        String normalizedQuery;
        try {
            normalizedQuery = UnicodeRetrievalTokenizer.analyzeQuery(goal).normalized();
        } catch (RuntimeException invalidQuery) {
            return new RetrievalResult(List.of(), new RetrievalConfidence(0, 0, 0, 0, true,
                    effectiveThresholds.forceDeepCheckOnEmpty(), RetrievalFailureReason.PACK_SCHEMA_INVALID.code()));
        }
        RetrievalTurnSnapshot activeSnapshot = snapshot();
        if (requestedSnapshot != null && !requestedSnapshot.equals(activeSnapshot)) {
            // A stale caller must not silently mix a new preference with this immutable service.
            return new RetrievalResult(List.of(), new RetrievalConfidence(0, 0, 0, 0, true,
                    effectiveThresholds.forceDeepCheckOnEmpty(), RetrievalFailureReason.CACHE_PROVENANCE_MISMATCH.code()));
        }
        if (isEnglishCanonicalLane(activeSnapshot)) {
            if (learned != null && learned.postingCount() > 0
                    && activeSnapshot != null && activeSnapshot.learningAllowed()) {
                return englishRetrieveWithLearned(goal, normalizedQuery, topK, categoryFilter,
                        effectiveThresholds, activeSnapshot);
            }
            return english.retrieveWithConfidence(goal, topK, categoryFilter, effectiveThresholds);
        }
        if (curated == null && activeSnapshot != null && activeSnapshot.isAvailableLocalizedPack()) {
            // A sealed localized turn cannot silently execute English retrieval under localized
            // provenance when its curated index is unavailable.
            return new RetrievalResult(List.of(), new RetrievalConfidence(0, 0, 0, 0, true,
                    effectiveThresholds.forceDeepCheckOnEmpty(),
                    RetrievalFailureReason.PACK_UNAVAILABLE.code()));
        }
        if (activeSnapshot == null || !activeSnapshot.isAvailableLocalizedPack()) {
            // A pack fault is a bounded English fallback.  No full-command-list substitution happens here.
            return english.retrieveWithConfidence(goal, topK, categoryFilter, effectiveThresholds);
        }
        try {
            return localizedRetrieve(goal, normalizedQuery, topK, categoryFilter, effectiveThresholds,
                    activeSnapshot);
        } catch (RuntimeException localizedFailure) {
            // The query was already bounded above. Any remaining localized-lane failure commits the
            // one-way English fallback before returning hits, so this turn cannot learn fallback text.
            boolean transitioned = transitionToEnglishFallback(RetrievalFailureReason.PACK_SCHEMA_INVALID.code());
            if (!transitioned && turn != null && turn.isSealed()) {
                return new RetrievalResult(List.of(), new RetrievalConfidence(0, 0, 0, 0, true,
                        effectiveThresholds.forceDeepCheckOnEmpty(),
                        RetrievalFailureReason.PACK_SCHEMA_INVALID.code()));
            }
            return english.retrieveWithConfidence(goal, topK, categoryFilter, effectiveThresholds);
        }
    }

    private RetrievalResult localizedRetrieve(String goal, String normalized, int topK, Set<String> categoryFilter,
                                              RetrievalConfidenceThresholds thresholds,
                                              RetrievalTurnSnapshot activeSnapshot) {
        int fanout = Math.min(english.documentCount(), Math.max(topK, CANDIDATE_MULTIPLIER * topK));
        List<RetrievalHit> canonicalHits = english.retrieve(goal, fanout);
        List<String> canonicalIds = canonicalHits.stream().map(RetrievalHit::toolId).toList();
        LocalizedAliasIndex.PreparedQuery curatedQuery = curated.prepareQuery(goal);
        List<String> aliasIds = curated.rankedAliases(curatedQuery, fanout);
        List<String> glossIds = curated.rankedGlosses(curatedQuery, fanout);
        List<String> learnedIds = rankedLearned(goal, fanout, activeSnapshot);
        Map<String, Candidate> candidates = new LinkedHashMap<>();

        String canonicalExact = canonicalExact(normalized);
        String curatedExact = null;
        if (canonicalExact != null) candidates.put(canonicalExact,
                Candidate.exact(canonicalExact, RetrievalEvidenceKind.CANONICAL_EXACT, 1.0));
        if (canonicalExact == null) {
            curatedExact = curated.exactAlias(goal);
            if (curatedExact != null) candidates.put(curatedExact,
                    Candidate.exact(curatedExact, RetrievalEvidenceKind.CURATED_EXACT, 0.95));
        }

        List<String> canonicalAdmissionIds = canonicalIds;
        if (canonicalExact == null && curatedExact == null) {
            Set<String> localeEvidenceIds = new HashSet<>(aliasIds);
            localeEvidenceIds.addAll(glossIds);
            localeEvidenceIds.addAll(learnedIds);
            if (!localeEvidenceIds.isEmpty()) {
                canonicalAdmissionIds = canonicalIds.stream()
                        .filter(localeEvidenceIds::contains)
                        .toList();
            } else if (!canonicalIds.isEmpty()
                    && canonicalCoverage(goal, canonicalIds.get(0)) < thresholds.weakTokenCoverage()) {
                // A localized turn may use a strong English sparse fallback, but incidental low-coverage
                // English matches must not turn an otherwise rejected localized phrase into an intent.
                canonicalAdmissionIds = List.of();
            }
        }
        admitLane(candidates, canonicalAdmissionIds, RetrievalEvidenceKind.CANONICAL_SPARSE, 1.0);
        admitLane(candidates, aliasIds, RetrievalEvidenceKind.CURATED_ALIAS, 1.0);
        admitLane(candidates, glossIds, RetrievalEvidenceKind.CURATED_GLOSS, GLOSS_WEIGHT);
        Set<String> admittedForSlots = new HashSet<>(candidates.keySet());
        List<String> slotIds = curated.rankedSlots(curatedQuery, admittedForSlots, fanout);
        admitLane(candidates, slotIds, RetrievalEvidenceKind.CURATED_SLOT, SLOT_WEIGHT);
        admitLane(candidates, learnedIds, RetrievalEvidenceKind.LEARNED, LEARNED_WEIGHT);

        for (Candidate candidate : candidates.values()) {
            candidate.applyRank(canonicalIds, RetrievalEvidenceKind.CANONICAL_SPARSE);
            candidate.applyRank(aliasIds, RetrievalEvidenceKind.CURATED_ALIAS);
            candidate.applyRank(glossIds, RetrievalEvidenceKind.CURATED_GLOSS);
            if (admittedForSlots.contains(candidate.id())) candidate.applyRank(slotIds, RetrievalEvidenceKind.CURATED_SLOT);
            candidate.applyRank(learnedIds, RetrievalEvidenceKind.LEARNED);
            if (!candidate.exact()) candidate.score = candidate.weightedScore();
        }
        ArrayList<Candidate> ordered = new ArrayList<>(candidates.values());
        ordered.removeIf(candidate -> categoryFilter != null && !categoryFilter.isEmpty()
                && !matchesCategory(candidate.id(), categoryFilter));
        ordered.sort(Comparator.comparing((Candidate candidate) -> candidate.exact()).reversed()
                .thenComparing(Comparator.comparingDouble(Candidate::score).reversed())
                .thenComparing(Candidate::id));
        int limit = Math.min(topK, ordered.size());
        ArrayList<RetrievalHit> hits = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) hits.add(ordered.get(i).toHit());
        RetrievalConfidence confidence = confidence(goal, hits, thresholds, curatedQuery);
        return new RetrievalResult(List.copyOf(hits), confidence);
    }

    private RetrievalResult englishRetrieveWithLearned(
            String goal, String normalized, int topK, Set<String> categoryFilter,
            RetrievalConfidenceThresholds thresholds, RetrievalTurnSnapshot activeSnapshot) {
        int fanout = Math.min(english.documentCount(), Math.max(topK, CANDIDATE_MULTIPLIER * topK));
        List<RetrievalHit> canonicalHits = english.retrieve(goal, fanout);
        List<String> canonicalIds = canonicalHits.stream().map(RetrievalHit::toolId).toList();
        List<String> learnedIds = rankedLearned(goal, fanout, activeSnapshot);
        Map<String, Candidate> candidates = new LinkedHashMap<>();

        String canonicalExact = canonicalExact(normalized);
        if (canonicalExact != null) candidates.put(canonicalExact,
                Candidate.exact(canonicalExact, RetrievalEvidenceKind.CANONICAL_EXACT, 1.0));
        admitLane(candidates, canonicalIds, RetrievalEvidenceKind.CANONICAL_SPARSE, 1.0);
        admitLane(candidates, learnedIds, RetrievalEvidenceKind.LEARNED, LEARNED_WEIGHT);

        for (Candidate candidate : candidates.values()) {
            candidate.applyRank(canonicalIds, RetrievalEvidenceKind.CANONICAL_SPARSE);
            candidate.applyRank(learnedIds, RetrievalEvidenceKind.LEARNED);
            if (!candidate.exact()) candidate.score = candidate.weightedScore();
        }
        ArrayList<Candidate> ordered = new ArrayList<>(candidates.values());
        ordered.removeIf(candidate -> categoryFilter != null && !categoryFilter.isEmpty()
                && !matchesCategory(candidate.id(), categoryFilter));
        ordered.sort(Comparator.comparing((Candidate candidate) -> candidate.exact()).reversed()
                .thenComparing(Comparator.comparingDouble(Candidate::score).reversed())
                .thenComparing(Candidate::id));
        int limit = Math.min(topK, ordered.size());
        ArrayList<RetrievalHit> hits = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) hits.add(ordered.get(i).toHit());
        return new RetrievalResult(List.copyOf(hits), confidence(goal, hits, thresholds, null));
    }

    private void admitLane(Map<String, Candidate> candidates, List<String> ids,
                           RetrievalEvidenceKind kind, double ignoredWeight) {
        for (String id : ids) {
            if (!CanonicalCommandContracts.isRetrievable(id)) continue;
            Candidate candidate = candidates.computeIfAbsent(id, Candidate::sparse);
            candidate.admit(kind);
        }
    }

    private String canonicalExact(String normalized) {
        for (ToolDocument doc : english.getRegistry().values()) {
            if (UnicodeRetrievalTokenizer.normalize(doc.id()).equals(normalized)
                    || UnicodeRetrievalTokenizer.normalize(doc.name()).equals(normalized)) return doc.id();
        }
        return null;
    }

    private boolean matchesCategory(String id, Set<String> filters) {
        ToolDocument doc = english.getRegistry().getDocument(id);
        return doc != null && doc.categoryTags().stream().anyMatch(filters::contains);
    }

    private List<String> rankedLearned(String goal, int fanout, RetrievalTurnSnapshot activeSnapshot) {
        if (learned == null || activeSnapshot == null || !activeSnapshot.learningAllowed()
                || !learned.locale().equals(activeSnapshot.activeRetrievalLocale())) return List.of();
        return optionalLearnedRanks(() -> learned.ranked(goal, fanout));
    }

    static List<String> optionalLearnedRanks(Supplier<List<String>> ranker) {
        if (ranker == null) return List.of();
        try {
            List<String> ranked = ranker.get();
            return ranked == null ? List.of() : ranked;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private RetrievalConfidence confidence(String goal, List<RetrievalHit> hits,
                                           RetrievalConfidenceThresholds thresholds,
                                           LocalizedAliasIndex.PreparedQuery curatedQuery) {
        if (hits.isEmpty()) return emptyConfidence(thresholds);
        RetrievalHit top = hits.get(0);
        double second = hits.size() > 1 ? hits.get(1).score() : 0.0;
        double gap = (top.score() - second) / Math.max(top.score(), 1e-9);
        if (top.exactAuthority()) {
            String reason = top.evidenceKind() == RetrievalEvidenceKind.CANONICAL_EXACT
                    ? RetrievalConfidence.REASON_CANONICAL_EXACT : RetrievalConfidence.REASON_CURATED_EXACT;
            return new RetrievalConfidence(top.score(), second, gap, 1.0, false, false, reason);
        }
        double coverage = canonicalCoverage(goal, top.toolId());
        if (curatedQuery != null && top.rank(1) != Integer.MAX_VALUE) {
            // Measure the exact analyzed evidence that admitted this alias candidate, not a second
            // surface-token pass that mistakes filler/unseen slot values for missing intent support.
            coverage = Math.max(coverage, curated.admittedAliasTokenCoverage(curatedQuery, top.toolId()));
        }
        boolean learnedOnly = top.evidenceKind() == RetrievalEvidenceKind.LEARNED;
        boolean indirectOnly = top.evidenceKind() == RetrievalEvidenceKind.CURATED_GLOSS
                || top.evidenceKind() == RetrievalEvidenceKind.CURATED_SLOT;
        boolean parameterOnly = curatedQuery != null
                && curated.parameterOnlyEvidence(curatedQuery, top.toolId());
        boolean singleAliasFragment = curatedQuery != null && top.rank(1) != Integer.MAX_VALUE
                && curated.singleTokenAliasFragment(curatedQuery, top.toolId());
        // Fused scores/gaps are ranking diagnostics. Sparse support never grants exact authority,
        // and learned-only evidence still cannot suppress a weak-evidence retry.
        boolean weak = learnedOnly || indirectOnly || parameterOnly || singleAliasFragment
                || coverage < thresholds.weakTokenCoverage();
        String reason = learnedOnly ? RetrievalConfidence.REASON_LEARNED_ONLY
                : indirectOnly ? RetrievalConfidence.REASON_INDIRECT_ONLY
                : parameterOnly ? RetrievalConfidence.REASON_PARAMETER_ONLY
                : singleAliasFragment ? "single_alias_fragment" : weak
                ? RetrievalConfidence.REASON_LOW_COVERAGE
                : RetrievalConfidence.REASON_STRONG;
        return new RetrievalConfidence(top.score(), second, gap, coverage, false, weak, reason);
    }

    private double canonicalCoverage(String goal, String id) {
        CommandLocaleNormalizationProfiles.Profile profile = profile();
        Set<String> query = new LinkedHashSet<>(profile.tokenize(goal));
        if (query.isEmpty()) return 1.0;
        ToolDocument doc = english.getRegistry().getDocument(id);
        if (doc == null) return 0.0;
        Set<String> searchable = new LinkedHashSet<>(profile.tokenize(doc.indexedText()));
        int covered = 0;
        for (String token : query) if (searchable.contains(token)) covered++;
        return (double) covered / query.size();
    }

    private CommandLocaleNormalizationProfiles.Profile profile() {
        if (curated == null) return CommandLocaleNormalizationProfiles.require("en_us.v1");
        return CommandLocaleNormalizationProfiles.all().values().stream()
                .filter(value -> value.locale().equals(curated.locale())).findFirst().orElseThrow();
    }

    private boolean isEnglishCanonicalLane(RetrievalTurnSnapshot activeSnapshot) {
        return activeSnapshot == null
                || SupportedCommandLocales.EN_US.equals(activeSnapshot.activeRetrievalLocale());
    }

    private synchronized boolean transitionToEnglishFallback(String reason) {
        RetrievalTurnSnapshot current = snapshot();
        if (current == null || current.isEnglishFallback()
                || SupportedCommandLocales.EN_US.equals(current.activeRetrievalLocale())) return false;
        RetrievalTurnSnapshot candidate = RetrievalTurnSnapshot.withEnglishFallback(
                current.ownerUuid(), current.resolvedPreferenceLocale(), reason,
                current.canonicalCommandSetHash(), current.learnedRevision(), current.killSwitchState());
        if (turn != null) {
            try {
                snapshot = turn.commitEffectiveSnapshot(candidate);
                return true;
            } catch (IllegalStateException | IllegalArgumentException rejected) {
                return false;
            }
        }
        snapshot = candidate;
        return true;
    }

    private static RetrievalConfidence emptyConfidence(RetrievalConfidenceThresholds thresholds) {
        return new RetrievalConfidence(0, 0, 0, 0, true, thresholds.forceDeepCheckOnEmpty(),
                RetrievalConfidence.REASON_EMPTY);
    }

    @Override
    public ToolMetadataRegistry getRegistry() { return english.getRegistry(); }

    private static final class Candidate {
        private final String id;
        private final int[] ranks = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE};
        private int learnedRank = Integer.MAX_VALUE;
        // Start at the weakest authority so the first admitting lane establishes truthful provenance.
        // Starting at CANONICAL_SPARSE would incorrectly promote learned-only/curated-only candidates.
        private RetrievalEvidenceKind kind = RetrievalEvidenceKind.LEARNED;
        private boolean exact;
        private double score;

        private Candidate(String id) { this.id = id; }
        static Candidate sparse(String id) { return new Candidate(id); }
        static Candidate exact(String id, RetrievalEvidenceKind kind, double score) {
            Candidate candidate = new Candidate(id); candidate.kind = kind; candidate.exact = true; candidate.score = score; return candidate;
        }
        void admit(RetrievalEvidenceKind candidateKind) {
            if (authority(candidateKind) > authority(kind)) kind = candidateKind;
        }
        void applyRank(List<String> ids, RetrievalEvidenceKind lane) {
            int index = ids.indexOf(id);
            if (index < 0) return;
            int rank = index + 1;
            switch (lane) {
                case CANONICAL_SPARSE, CANONICAL_EXACT -> ranks[0] = Math.min(ranks[0], rank);
                case CURATED_ALIAS, CURATED_EXACT -> ranks[1] = Math.min(ranks[1], rank);
                case CURATED_GLOSS -> ranks[2] = Math.min(ranks[2], rank);
                case CURATED_SLOT -> ranks[3] = Math.min(ranks[3], rank);
                case LEARNED -> learnedRank = Math.min(learnedRank, rank);
            }
        }
        double weightedScore() {
            double score = term(ranks[0], 1.0) + term(ranks[1], 1.0) + term(ranks[2], GLOSS_WEIGHT);
            score += term(ranks[3], SLOT_WEIGHT) + term(learnedRank, LEARNED_WEIGHT);
            return score;
        }
        RetrievalHit toHit() { return new RetrievalHit(id, score, ranks, kind, exact); }
        String id() { return id; }
        boolean exact() { return exact; }
        double score() { return score; }
        private static double term(int rank, double weight) { return rank == Integer.MAX_VALUE ? 0.0 : weight / (RRF_K + rank); }
        private static int authority(RetrievalEvidenceKind kind) { return switch (kind) {
            case CANONICAL_EXACT -> 7; case CURATED_EXACT -> 6; case CANONICAL_SPARSE -> 5;
            case CURATED_ALIAS -> 4; case CURATED_GLOSS -> 3; case CURATED_SLOT -> 2; case LEARNED -> 1; }; }
    }
}
