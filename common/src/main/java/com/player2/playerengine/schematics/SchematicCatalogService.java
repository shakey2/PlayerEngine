package com.player2.playerengine.schematics;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.multiversion.schematic.BlockEntityPayloadBridge;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Cell;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.CardinalRotation;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Dimensions;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprint.Point;
import com.player2.playerengine.tasks.construction.schematic.SchematicBlueprintValidator;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.core.HolderLookup;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

/** Immutable-generation catalog and local deterministic matcher for reviewed schematics. */
public final class SchematicCatalogService {
    public static final ResourceLocation CATALOG_RESOURCE =
            ResourceLocation.fromNamespaceAndPath("playerengine", "schematic_catalog/v1/catalog.json");
    public static final ResourceLocation PUBLISHED_REVISIONS_RESOURCE =
            ResourceLocation.fromNamespaceAndPath("playerengine", "schematic_catalog/v1/published-revisions.json");
    public static final ResourceLocation BLOCK_ENTITY_POLICY_RESOURCE =
            ResourceLocation.fromNamespaceAndPath("playerengine", "schematic_catalog/v1/vanilla-block-entity-policy.json");
    public static final ResourceLocation PLACEMENT_POLICY_RESOURCE =
            ResourceLocation.fromNamespaceAndPath("playerengine", "schematic_catalog/v1/vanilla-placement-policy.json");
    public static final ResourceLocation BLUEPRINT_VECTORS_RESOURCE =
            ResourceLocation.fromNamespaceAndPath("playerengine", "schematic_catalog/v1/blueprint-v1-reference-vectors.json");
    public static final String CATALOG_ID = "playerengine:reviewed-schematics-v1";
    public static final String MATCHING_POLICY = "schematic-match-v1";
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_CATALOG_BYTES = 512 * 1024;
    public static final int MAX_AUTHORITY_BYTES = 2 * 1024 * 1024;
    public static final int MAX_ENTRIES = 256;
    public static final int MAX_STRING_CHARS = 512;
    public static final int MAX_ARRAY_ENTRIES = 128;
    public static final int MAX_QUERY_CODE_POINTS = 512;
    public static final int MAX_QUERY_UTF8_BYTES = 2_048;
    public static final int MAX_FAMILY_CHARS = 128;
    public static final double MIN_MATCH_SCORE = 0.60d;
    public static final double MIN_RUNNER_UP_MARGIN = 0.12d;
    public static final double NEAR_NEGATIVE_THRESHOLD = 0.84d;

    private static final double MIN_TOKEN_SIMILARITY = 0.62d;
    private static final Set<String> MATCH_FILLER_TOKENS = Set.of(
            "a", "an", "and", "build", "construct", "create", "for", "from", "get", "getting",
            "find", "fetch", "fresh", "locate", "locating", "make", "me", "of", "please", "the", "this",
            "to", "want", "with", "area", "basic", "straightforward", "surrounded");
    private static final Set<String> WEAK_MATCH_TOKENS = Set.of(
            "bookshelf", "bookshelves", "design", "platform", "simple", "structure", "table", "tables",
            "wall");
    private static final Set<String> MATCH_GENERIC_FACET_TOKENS = Set.of(
            "big", "small", "tiny", "large", "compact", "simple", "modern", "rustic", "stable",
            "basic", "straightforward", "maximum", "max", "level", "design", "platform", "structure",
            "style", "layout", "construction", "default", "variant", "vanilla", "oak", "stone", "wood",
            "wooden", "birch", "spruce", "zero", "one", "two", "three", "four", "five", "six", "seven",
            "eight", "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
            "seventeen", "eighteen", "nineteen", "twenty", "first", "second", "third", "fourth", "fifth",
            "sixth", "seventh", "eighth", "ninth", "tenth", "eleventh", "twelfth", "thirteenth",
            "fourteenth", "fifteenth", "sixteenth", "seventeenth", "eighteenth", "nineteenth", "twentieth",
            "layer", "layers", "tier", "tiers");
    private static final Pattern COUNT_BEFORE_LAYER = Pattern.compile(
            "\\b(one|two|three|four|five|six|seven|eight|nine|ten|10|1|2|3|4|5|6|7|8|9)"
                    + "\\s+(?:construction\\s+)?(?:layer|layers|tier|tiers)\\b");
    private static final Pattern LAYER_BEFORE_COUNT = Pattern.compile(
            "\\b(?:layer|layers|tier|tiers)\\s+(one|two|three|four|five|six|seven|eight|nine|ten|10|1|2|3|4|5|6|7|8|9)\\b");

    private static final Set<String> CONTRACT_ROOT_KEYS = Set.of(
            "schemaVersion", "generationContract", "entries");
    private static final Set<String> ENTRY_KEYS = Set.of(
            "schematicId", "familyId", "variantId", "defaultVariant", "semanticRevision",
            "availability", "canonicalName", "playerNameKey", "description",
            "shortDescriptions", "shortDescriptionKeys", "dimensions", "front",
            "navigationAnchor", "requiredAirCells", "actionClearanceCells", "resource",
            "payloadSha256", "aliases", "nonIntents", "confusables", "contentFacts",
            "semanticFingerprintSha256", "allowedRotations");
    private static final Set<String> SHORT_DESCRIPTION_KEYS = Set.of("inProgress", "completed");
    private static final Set<String> DIMENSION_KEYS = Set.of("width", "height", "depth");
    private static final Set<String> POINT_KEYS = Set.of("x", "y", "z");
    private static final Pattern DIGEST = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Set<String> LEDGER_ROOT_KEYS = Set.of(
            "schemaVersion", "catalogReleaseSequence", "parentLedgerSha256", "revisions");
    private static final Set<String> LEDGER_REVISION_KEYS = Set.of(
            "schematicId", "semanticRevision", "semanticFingerprintSha256",
            "reviewEvidenceSha256", "retainedTranslationKeys", "minecraftLines");
    private static final Set<String> LEDGER_LINE_KEYS = Set.of("resource", "payloadSha256");
    private static final Set<String> LEDGER_MINECRAFT_LINES = Set.of("1.20.1", "1.21.1");
    private static final int APPROVED_RELEASE_SEQUENCE = 1;
    private static final String APPROVED_PARENT_LEDGER_SHA256 =
            "314ee78c3852052bd5a6614b71e684dcb4d6cecc086e172811aa3dd6b714ad8b";
    private static final String APPROVED_LEDGER_SHA256 =
            "c0dbeb9e30fa368b426bd8b48262d877975db82e308d4d175fc79eadc81005a1";
    private static final String APPROVED_CATALOG_SHA256 =
            "a5e9127d75a5e65e35393f4990d5e9244ca553e0873732f4f17f6f5d5936ec37";
    private static final String APPROVED_BLOCK_ENTITY_POLICY_SHA256 =
            "95720456ef93b89137b91cd595f8c46888915b656292794d5f6851be701e7623";
    private static final String APPROVED_PLACEMENT_POLICY_SHA256 =
            "eef29d02f88882c43281a6b8cac26e6913ae396475f802c3a24736194517ff06";
    private static final String APPROVED_BLUEPRINT_VECTORS_SHA256 =
            "22278d6f7ef3119e908245e4688249dc2ebbb99d9a7655a3d32c0ec64def5d46";
    private static final String APPROVED_NORMALIZER_SHA256 =
            "91ed336e376c7edfeb592a53c4a422bd55af9b07c50e1d64dd5d89b1e390ee44";
    private static final Set<String> APPROVED_REVIEW_EVIDENCE_SHA256 = Set.of(
            "ed69d1fde21de9a8df1b82738c1b3cee8a69e373a2474090f0c166597f37af13");
    private static final Pattern COUNT_FACT = Pattern.compile(
            "^(\\d+|one|two|three|four|five|six|seven|eight|nine|ten|fifteen)\\s+(.+)$");
    private static final Pattern ENCHANTING_POWER_FACT = Pattern.compile(
            "^vanilla enchanting power (\\d+)$");
    private static final Pattern ENCHANTING_LEVEL_FACT = Pattern.compile(
            "^third tier level (\\d+) enchanting$");
    private static final Set<String> GENERIC_PROSE = Set.of(
            "n/a", "na", "none", "unknown", "unnamed", "placeholder", "todo", "test", "example");

    private final BoundedStructureResourceLoader loader;
    private volatile CatalogSnapshot snapshot = CatalogSnapshot.unavailable(
            CatalogState.CATALOG_UNAVAILABLE, "catalog_unavailable");

    public enum CatalogState {
        AVAILABLE,
        CATALOG_INVALID,
        CATALOG_UNAVAILABLE;

        public boolean available() {
            return this == AVAILABLE;
        }
    }

    public enum MatchKind {
        EXACT_CANONICAL,
        EXACT_ALIAS,
        FAMILY_DEFAULT,
        SCORED,
        NO_MATCH,
        AMBIGUOUS,
        NEGATIVE,
        UNAVAILABLE
    }

    /** Fixed outcome of one off-thread/side-loaded candidate reload. */
    public record CatalogOutcome(
            CatalogState state,
            String generation,
            String controlledReason,
            int entryCount) {
        public CatalogOutcome {
            state = state == null ? CatalogState.CATALOG_INVALID : state;
            generation = generation == null ? "" : generation;
            controlledReason = controlledReason == null ? "" : controlledReason;
            if (entryCount < 0 || entryCount > MAX_ENTRIES) {
                throw new IllegalArgumentException("invalid catalog entry count");
            }
        }

        public boolean published() {
            return state == CatalogState.AVAILABLE;
        }

        public boolean available() {
            return published();
        }
    }

    /** A match contains only immutable catalog authority; the query is intentionally not retained. */
    public record MatchResult(
            MatchKind kind,
            SchematicCatalogEntry entry,
            double score,
            double runnerUpScore,
            String generation,
            String controlledReason) {
        public MatchResult {
            kind = kind == null ? MatchKind.NO_MATCH : kind;
            score = finiteScore(score);
            runnerUpScore = finiteScore(runnerUpScore);
            generation = generation == null ? "" : generation;
            controlledReason = controlledReason == null ? "" : controlledReason;
            if (entry == null && (kind == MatchKind.EXACT_CANONICAL
                    || kind == MatchKind.EXACT_ALIAS
                    || kind == MatchKind.FAMILY_DEFAULT
                    || kind == MatchKind.SCORED)) {
                throw new IllegalArgumentException("positive match requires an entry");
            }
        }

        public boolean matched() {
            return entry != null && kind != MatchKind.UNAVAILABLE
                    && kind != MatchKind.NO_MATCH && kind != MatchKind.AMBIGUOUS
                    && kind != MatchKind.NEGATIVE;
        }

        public Optional<SchematicCatalogEntry> entryOptional() {
            return Optional.ofNullable(entry);
        }

        private static double finiteScore(double value) {
            return Double.isFinite(value) && value >= 0.0d ? value : 0.0d;
        }
    }

    public SchematicCatalogService() {
        this(new BoundedStructureResourceLoader());
    }

    public SchematicCatalogService(BoundedStructureResourceLoader loader) {
        this.loader = loader == null ? new BoundedStructureResourceLoader() : loader;
    }

    /**
     * Parses and validates a complete candidate generation off to the side, then publishes one
     * immutable snapshot.  A failure replaces the searchable generation with an unavailable/invalid
     * snapshot; no rows from the candidate or stale generation remain searchable.
     */
    public CatalogOutcome reload(
            HolderLookup.Provider registries, ResourceManager resourceManager) {
        if (registries == null || resourceManager == null) {
            return publish(CatalogState.CATALOG_UNAVAILABLE, "catalog_unavailable", List.of(), Map.of(), "");
        }
        Optional<Resource> resource;
        try {
            resource = resourceManager.getResource(CATALOG_RESOURCE);
        } catch (RuntimeException unavailable) {
            return publish(CatalogState.CATALOG_UNAVAILABLE, "catalog_unavailable", List.of(), Map.of(), "");
        }
        if (resource == null || resource.isEmpty()) {
            return publish(CatalogState.CATALOG_UNAVAILABLE, "catalog_unavailable", List.of(), Map.of(), "");
        }
        try {
            byte[] manifestBytes;
            try (InputStream input = resource.get().open()) {
                manifestBytes = readBoundedBytes(input);
            } catch (IOException unavailable) {
                return publish(CatalogState.CATALOG_UNAVAILABLE, "catalog_unavailable", List.of(), Map.of(), "");
            }

            ParsedManifest manifest = parseManifest(decodeBoundedUtf8(manifestBytes));
            validateApprovedAuthority(resourceManager, manifest, manifestBytes);
            List<ParsedRow> rows = manifest.rows;
            Set<String> resourceSet = exactResourceSet(resourceManager);
            Set<String> rowResources = new HashSet<>();
            for (ParsedRow row : rows) {
                if (!rowResources.add(row.resource)) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_duplicate_resource");
                }
            }
            if (!resourceSet.equals(rowResources)) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_resource_set_mismatch");
            }

            ArrayList<SchematicCatalogEntry> candidate = new ArrayList<>(rows.size());
            for (ParsedRow row : rows) {
                candidate.add(loadEntry(registries, resourceManager, row));
            }
            Map<SchematicCatalogEntry.RevisionKey, SchematicCatalogEntry> byRevision =
                    validateCrossRow(candidate);
            String generation = generationDigest(manifest.contract, candidate);
            return publish(CatalogState.AVAILABLE, "catalog_loaded", candidate, byRevision, generation);
        } catch (CatalogFailure invalid) {
            return publish(invalid.state, invalid.reason, List.of(), Map.of(), "");
        } catch (RuntimeException malformed) {
            return publish(CatalogState.CATALOG_INVALID, "catalog_invalid", List.of(), Map.of(), "");
        }
    }

    public CatalogState state() {
        return snapshot.state;
    }

    /** Bounded SHA-256 generation digest, or empty while unavailable/invalid. */
    public String generation() {
        return snapshot.generation;
    }

    public Optional<SchematicCatalogEntry> byRevision(SchematicCatalogEntry.RevisionKey revisionKey) {
        if (revisionKey == null || !snapshot.state.available()) {
            return Optional.empty();
        }
        return Optional.ofNullable(snapshot.byRevision.get(revisionKey));
    }

    public Optional<SchematicCatalogEntry> byRevision(
            String schematicId, int semanticRevision, String semanticFingerprintSha256) {
        try {
            return byRevision(new SchematicCatalogEntry.RevisionKey(
                    schematicId, semanticRevision, semanticFingerprintSha256));
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    public MatchResult match(String request) {
        CatalogSnapshot current = snapshot;
        if (!current.state.available()) {
            return new MatchResult(
                    MatchKind.UNAVAILABLE, null, 0.0d, 0.0d, current.generation,
                    current.state == CatalogState.CATALOG_INVALID
                            ? "catalog_invalid" : "catalog_unavailable");
        }
        if (!validQueryBounds(request)) {
            return noMatch(current, "no_match");
        }
        String normalized = SchematicCatalogEntry.normalizedMatchText(request);
        if (normalized.isEmpty() || !validQueryBounds(normalized)) {
            return noMatch(current, "no_match");
        }

        for (SchematicCatalogEntry entry : current.entries) {
            if (entry.availableForNewBuild()
                    && (entry.exactNegativeOrConfusableMatch(normalized)
                    || negativePhraseMatch(normalized, entry))) {
                return new MatchResult(
                        MatchKind.NEGATIVE, null, 0.0d, 0.0d, current.generation, "negative_or_confusable");
            }
        }
        ExactMatch exact = exactCandidate(request, current.exactCandidates);
        if (exact.matched()) {
            SchematicCatalogEntry entry = current.positiveById.get(exact.id());
            if (entry != null) {
                return new MatchResult(
                        exact.kind(), entry, 1.0d, 0.0d, current.generation, exact.reason());
            }
        }

        if (hasNegativeCollision(nearestNegativeSimilarity(current.entries, normalized))) {
            return new MatchResult(
                    MatchKind.NEGATIVE, null, 0.0d, 0.0d, current.generation, "negative_or_confusable");
        }
        List<ScoredEntry> ranked = current.rank(normalized);
        if (ranked.isEmpty()) {
            return noMatch(current, "no_match");
        }
        double runnerUp = ranked.size() > 1 ? ranked.get(1).score : 0.0d;
        MatchKind scoredKind = classifyScored(
                ranked.get(0).score, runnerUp, ranked.size() > 1);
        if (scoredKind == MatchKind.NO_MATCH) {
            return noMatch(current, "no_match");
        }
        if (scoredKind == MatchKind.AMBIGUOUS) {
            return new MatchResult(
                    MatchKind.AMBIGUOUS, null, ranked.get(0).score, runnerUp,
                    current.generation, "ambiguous_match");
        }
        return new MatchResult(
                MatchKind.SCORED, ranked.get(0).entry, ranked.get(0).score, runnerUp,
                current.generation, "scored_match");
    }

    static MatchKind classifyScored(double topScore, double runnerUpScore, boolean hasRunnerUp) {
        if (!Double.isFinite(topScore) || topScore < MIN_MATCH_SCORE) {
            return MatchKind.NO_MATCH;
        }
        if (!hasRunnerUp) {
            return MatchKind.SCORED;
        }
        if (!Double.isFinite(runnerUpScore) || runnerUpScore < 0.0d) {
            return MatchKind.NO_MATCH;
        }
        double relativeMargin = (topScore - runnerUpScore) / Math.max(topScore, 1.0e-9d);
        return relativeMargin >= MIN_RUNNER_UP_MARGIN ? MatchKind.SCORED : MatchKind.AMBIGUOUS;
    }

    static boolean validQueryBounds(String value) {
        return value != null
                && value.codePointCount(0, value.length()) <= MAX_QUERY_CODE_POINTS
                && value.getBytes(StandardCharsets.UTF_8).length <= MAX_QUERY_UTF8_BYTES;
    }

    static boolean hasNegativeCollision(double similarity) {
        return Double.isFinite(similarity) && similarity >= NEAR_NEGATIVE_THRESHOLD;
    }

    /** Pure bounded matcher used by the live snapshot and the deterministic policy fixtures. */
    static CandidateDecision evaluateCandidates(String request, List<MatchCandidate> candidates) {
        List<CandidateScore> ranked = rankCandidates(request, candidates);
        if (ranked.isEmpty()) {
            return new CandidateDecision(MatchKind.NO_MATCH, "", 0.0d, 0.0d);
        }
        CandidateScore top = ranked.get(0);
        boolean hasRunnerUp = ranked.size() > 1;
        double runnerUp = hasRunnerUp ? ranked.get(1).score() : 0.0d;
        MatchKind kind = classifyScored(top.score(), runnerUp, hasRunnerUp);
        return new CandidateDecision(kind, kind == MatchKind.SCORED ? top.id() : "",
                top.score(), runnerUp);
    }

    static List<CandidateScore> rankCandidates(String request, List<MatchCandidate> candidates) {
        if (!validQueryBounds(request) || candidates == null || candidates.size() > MAX_ENTRIES) {
            return List.of();
        }
        String normalized = SchematicCatalogEntry.normalizedMatchText(request);
        if (normalized.isEmpty() || !validQueryBounds(normalized)) {
            return List.of();
        }
        Set<String> queryTokens = meaningfulTokens(normalized);
        if (queryTokens.size() < 2) {
            return List.of();
        }

        HashSet<String> allVariantFacets = new HashSet<>();
        for (MatchCandidate candidate : candidates) {
            if (candidate != null) allVariantFacets.addAll(meaningfulTokens(candidate.variantId()));
        }
        ArrayList<CandidateScore> ranked = new ArrayList<>(candidates.size());
        for (MatchCandidate candidate : candidates) {
            if (candidate == null || !compatible(normalized, candidate, allVariantFacets)) {
                continue;
            }
            double score = scoreCandidate(normalized, queryTokens, candidate);
            if (Double.isFinite(score) && score > 0.0d) {
                ranked.add(new CandidateScore(candidate.id(), score));
            }
        }
        ranked.sort(Comparator.comparingDouble(CandidateScore::score).reversed()
                .thenComparing(CandidateScore::id));
        return List.copyOf(ranked);
    }

    /** Exact canonical/alias/family semantics shared by the live fast path and policy fixtures. */
    static ExactMatch exactCandidate(String request, List<ExactCandidate> candidates) {
        if (!validQueryBounds(request) || candidates == null || candidates.size() > MAX_ENTRIES) {
            return ExactMatch.none();
        }
        String normalized = SchematicCatalogEntry.normalizedMatchText(request);
        if (normalized.isEmpty() || !validQueryBounds(normalized)) {
            return ExactMatch.none();
        }
        for (ExactCandidate candidate : candidates) {
            if (candidate == null) continue;
            if (SchematicCatalogEntry.normalizedMatchText(candidate.canonicalName()).equals(normalized)) {
                return new ExactMatch(MatchKind.EXACT_CANONICAL, candidate.id(), "exact_canonical");
            }
            // Preserve an exact machine family ID before alias normalization turns '_' into spaces.
            if (candidate.defaultVariant() && candidate.familyId().equals(request)) {
                return new ExactMatch(MatchKind.FAMILY_DEFAULT, candidate.id(), "family_default");
            }
            for (String alias : candidate.aliases()) {
                if (SchematicCatalogEntry.normalizedMatchText(alias).equals(normalized)) {
                    return new ExactMatch(MatchKind.EXACT_ALIAS, candidate.id(), "exact_alias");
                }
            }
        }
        for (ExactCandidate candidate : candidates) {
            if (candidate != null && candidate.defaultVariant()
                    && SchematicCatalogEntry.normalizedMatchText(candidate.familyId()).equals(normalized)) {
                return new ExactMatch(MatchKind.FAMILY_DEFAULT, candidate.id(), "family_default");
            }
        }
        return ExactMatch.none();
    }

    private static boolean negativePhraseMatch(String normalized, SchematicCatalogEntry entry) {
        return containsOrderedPhrase(normalized, entry.nonIntents())
                || containsReviewedConfusable(normalized, entry)
                || containsReviewedWeakNegativeToken(normalized, entry.confusables());
    }

    private static boolean containsOrderedPhrase(String normalized, List<String> phrases) {
        List<String> queryTokens = normalizedTokens(normalized);
        for (String phrase : phrases) {
            if (containsContiguousSublist(queryTokens, normalizedTokens(phrase))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsReviewedConfusable(String normalized, SchematicCatalogEntry entry) {
        List<String> queryTokens = meaningfulTokenList(normalized);
        if (queryTokens.isEmpty()) return false;
        for (String phrase : entry.confusables()) {
            List<String> phraseTokens = meaningfulTokenList(phrase);
            if (containsContiguousSublist(queryTokens, phraseTokens)
                    && !hasReviewedDiscriminator(queryTokens, phraseTokens, entry)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasReviewedDiscriminator(
            List<String> queryTokens, List<String> phraseTokens, SchematicCatalogEntry entry) {
        LinkedHashSet<String> discriminators = new LinkedHashSet<>();
        discriminators.addAll(meaningfulTokens(entry.canonicalName()));
        discriminators.addAll(meaningfulTokens(entry.familyId()));
        for (String alias : entry.aliases()) discriminators.addAll(meaningfulTokens(alias));
        for (String fact : entry.contentFacts()) discriminators.addAll(meaningfulTokens(fact));
        HashSet<String> excluded = new HashSet<>(phraseTokens);
        if (excluded.contains("bookshelf") || excluded.contains("bookshelves")) {
            excluded.add("bookshelf");
            excluded.add("bookshelves");
        }
        discriminators.removeAll(excluded);
        discriminators.removeAll(meaningfulTokens(entry.variantId()));
        discriminators.removeIf(token -> MATCH_GENERIC_FACET_TOKENS.contains(token) || token.matches("\\d+"));
        for (String queryToken : queryTokens) {
            if (discriminators.contains(queryToken)
                    || ("bookshelf".equals(queryToken) && discriminators.contains("bookshelves"))
                    || ("bookshelves".equals(queryToken) && discriminators.contains("bookshelf"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsContiguousSublist(List<String> tokens, List<String> phraseTokens) {
        if (phraseTokens.isEmpty() || phraseTokens.size() > tokens.size()) return false;
        for (int start = 0; start <= tokens.size() - phraseTokens.size(); start++) {
            if (tokens.subList(start, start + phraseTokens.size()).equals(phraseTokens)) return true;
        }
        return false;
    }

    private static boolean containsReviewedWeakNegativeToken(String normalized, List<String> phrases) {
        List<String> queryTokens = meaningfulTokenList(normalized);
        if (queryTokens.size() != 1 || !queryTokens.iterator().next().matches("bookshelf|bookshelves|table|tables|wall")) {
            return false;
        }
        String token = queryTokens.iterator().next();
        for (String phrase : phrases) {
            List<String> phraseTokens = meaningfulTokenList(phrase);
            if (phraseTokens.size() > 1 && phraseTokens.contains(token)) return true;
        }
        return false;
    }

    private static double scoreCandidate(
            String normalizedQuery, Set<String> queryTokens, MatchCandidate candidate) {
        String scoringQuery = String.join(" ", queryTokens);
        HashMap<String, Double> bestByToken = new HashMap<>();
        double bestFieldCoverage = 0.0d;
        double bestCharacterSimilarity = 0.0d;
        boolean coherentField = false;
        for (String field : candidate.evidenceFields()) {
            String normalizedField = SchematicCatalogEntry.normalizedMatchText(field);
            if (normalizedField.isEmpty()) {
                continue;
            }
            List<String> fieldTokens = List.copyOf(meaningfulTokens(normalizedField));
            double fieldCoverage = 0.0d;
            int fieldStrongTokens = 0;
            for (String queryToken : queryTokens) {
                double tokenScore = bestTokenSimilarity(queryToken, fieldTokens);
                fieldCoverage += tokenScore;
                bestByToken.merge(queryToken, tokenScore, Math::max);
                if (tokenScore >= MIN_TOKEN_SIMILARITY) fieldStrongTokens++;
            }
            coherentField |= fieldStrongTokens >= 2;
            bestFieldCoverage = Math.max(bestFieldCoverage,
                    fieldCoverage / Math.max(queryTokens.size(), 1));
            bestCharacterSimilarity = Math.max(bestCharacterSimilarity,
                    ngramSimilarity(scoringQuery, normalizedField, 3));
        }

        int strongTokens = 0;
        double totalCoverage = 0.0d;
        Set<String> matchedTokens = new HashSet<>();
        for (String queryToken : queryTokens) {
            double tokenScore = bestByToken.getOrDefault(queryToken, 0.0d);
            totalCoverage += tokenScore;
            if (tokenScore >= MIN_TOKEN_SIMILARITY) {
                strongTokens++;
                matchedTokens.add(queryToken);
            }
        }
        if (!coherentField || strongTokens != queryTokens.size()
                || !hasIdentityAnchor(queryTokens, candidate)
                || (matchedTokens.size() > 0
                && matchedTokens.stream().allMatch(WEAK_MATCH_TOKENS::contains))) {
            return 0.0d;
        }
        double coverage = totalCoverage / Math.max(queryTokens.size(), 1);
        return Math.min(1.0d, 0.70d * coverage
                + 0.20d * bestFieldCoverage + 0.10d * bestCharacterSimilarity);
    }

    private static boolean hasIdentityAnchor(Set<String> queryTokens, MatchCandidate candidate) {
        Set<String> variantTokens = meaningfulTokens(candidate.variantId());
        for (String identityField : List.of(candidate.canonicalName(), candidate.familyId())) {
            for (String identityToken : meaningfulTokens(identityField)) {
                if (variantTokens.contains(identityToken)) continue;
                for (String queryToken : queryTokens) {
                    if (tokenSimilarity(queryToken, identityToken) >= MIN_TOKEN_SIMILARITY) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static double bestTokenSimilarity(String queryToken, List<String> fieldTokens) {
        double best = 0.0d;
        for (String fieldToken : fieldTokens) {
            best = Math.max(best, tokenSimilarity(queryToken, fieldToken));
        }
        return best;
    }

    private static double tokenSimilarity(String left, String right) {
        if (left.equals(right)) {
            return 1.0d;
        }
        int maximumDistance = Math.min(2, Math.max(1,
                Math.max(left.length(), right.length()) / 4));
        int distance = boundedEditDistance(left, right, maximumDistance);
        int requiredPrefix = Math.max(left.length(), right.length()) >= 8 ? 4 : 3;
        if (distance <= maximumDistance && commonPrefixLength(left, right) >= requiredPrefix) {
            return 1.0d - (double) distance / Math.max(left.length(), right.length());
        }
        double ngram = ngramSimilarity(left, right, 3);
        return ngram >= 0.80d ? ngram : 0.0d;
    }

    private static int commonPrefixLength(String left, String right) {
        int length = 0;
        while (length < left.length() && length < right.length()
                && left.charAt(length) == right.charAt(length)) {
            length++;
        }
        return length;
    }

    private static int boundedEditDistance(String left, String right, int maximum) {
        if (Math.abs(left.length() - right.length()) > maximum) {
            return maximum + 1;
        }
        int[] previous = new int[right.length() + 1];
        for (int index = 0; index <= right.length(); index++) previous[index] = index;
        for (int row = 1; row <= left.length(); row++) {
            int[] current = new int[right.length() + 1];
            current[0] = row;
            int minimum = current[0];
            for (int column = 1; column <= right.length(); column++) {
                current[column] = left.charAt(row - 1) == right.charAt(column - 1)
                        ? previous[column - 1]
                        : 1 + Math.min(previous[column - 1],
                                Math.min(previous[column], current[column - 1]));
                minimum = Math.min(minimum, current[column]);
            }
            if (minimum > maximum) return maximum + 1;
            previous = current;
        }
        return previous[right.length()];
    }

    private static boolean compatible(
            String normalizedQuery, MatchCandidate candidate, Set<String> allVariantFacets) {
        Set<Integer> requestedLayers = layerCounts(normalizedQuery);
        Set<Integer> candidateLayers = layerCounts(String.join(" ", candidate.evidenceFields()));
        if (requestedLayers.size() > 1 || candidateLayers.size() > 1) {
            return false;
        }
        if (!requestedLayers.isEmpty()
                && (candidateLayers.isEmpty() || !requestedLayers.equals(candidateLayers))) {
            return false;
        }

        Set<String> candidateFacets = meaningfulTokens(candidate.variantId());
        for (String queryToken : meaningfulTokens(normalizedQuery)) {
            if (allVariantFacets.contains(queryToken) && !candidateFacets.contains(queryToken)) {
                return false;
            }
        }
        return true;
    }

    private static Set<Integer> layerCounts(String value) {
        String normalized = SchematicCatalogEntry.normalizedMatchText(value);
        LinkedHashSet<Integer> counts = new LinkedHashSet<>();
        Matcher before = COUNT_BEFORE_LAYER.matcher(normalized);
        while (before.find()) counts.add(parseLayerCount(before.group(1)));
        Matcher after = LAYER_BEFORE_COUNT.matcher(normalized);
        while (after.find()) counts.add(parseLayerCount(after.group(1)));
        counts.remove(null);
        return Collections.unmodifiableSet(counts);
    }

    private static Integer parseLayerCount(String token) {
        return switch (token) {
            case "one", "1" -> 1;
            case "two", "2" -> 2;
            case "three", "3" -> 3;
            case "four", "4" -> 4;
            case "five", "5" -> 5;
            case "six", "6" -> 6;
            case "seven", "7" -> 7;
            case "eight", "8" -> 8;
            case "nine", "9" -> 9;
            case "ten", "10" -> 10;
            default -> null;
        };
    }

    private static Set<String> meaningfulTokens(String value) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(meaningfulTokenList(value)));
    }

    private static List<String> meaningfulTokenList(String value) {
        List<String> result = new ArrayList<>();
        for (String token : normalizedTokens(value)) {
            if (!MATCH_FILLER_TOKENS.contains(token)) result.add(token);
        }
        return List.copyOf(result);
    }

    private static List<String> normalizedTokens(String value) {
        String normalized = SchematicCatalogEntry.normalizedMatchText(value);
        if (normalized.isEmpty()) return List.of();
        List<String> result = new ArrayList<>();
        for (String token : normalized.split(" ")) {
            if (!token.isEmpty()) result.add(normalizedMatchToken(token));
        }
        return List.copyOf(result);
    }

    private static String normalizedMatchToken(String token) {
        // Keep morphology normalization bounded to the reviewed structure vocabulary; global
        // stemming would merge unrelated item/action nouns and weaken confusable gates.
        return switch (token) {
            case "enchant", "enchanting", "enchantment", "enchantments" -> "enchant";
            default -> token;
        };
    }

    public List<SchematicCatalogEntry> entries() {
        return snapshot.entries;
    }

    private SchematicCatalogEntry loadEntry(
            HolderLookup.Provider registries, ResourceManager resourceManager, ParsedRow row) {
        ResourceLocation resource;
        try {
            resource = ResourceLocation.tryParse(row.resource);
            if (resource == null) {
                throw new IllegalArgumentException("invalid resource location");
            }
        } catch (RuntimeException invalid) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_resource_invalid");
        }
        BoundedStructureResourceLoader.LoadResult loaded =
                loader.load(registries, resourceManager, resource, row.payloadSha256);
        if (!loaded.success()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_payload_invalid");
        }
        SchematicBlueprint decoded = loaded.blueprint();
        if (!decoded.dimensions().equals(row.dimensions)) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_dimensions_mismatch");
        }
        SchematicBlueprint reviewedBlueprint;
        try {
            reviewedBlueprint = new SchematicBlueprint(
                    row.dimensions,
                    row.navigationAnchor,
                    decoded.cells(),
                    row.requiredAirCells,
                    row.actionClearanceCells);
        } catch (RuntimeException invalid) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_geometry_invalid");
        }
        try {
            SchematicCatalogEntry entry = new SchematicCatalogEntry(
                    row.schematicId,
                    row.familyId,
                    row.variantId,
                    row.defaultVariant,
                    row.semanticRevision,
                    row.availability,
                    row.canonicalName,
                    row.playerNameKey,
                    row.description,
                    row.shortDescriptions,
                    row.shortDescriptionKeys,
                    row.dimensions,
                    row.front,
                    row.navigationAnchor,
                    row.requiredAirCells,
                    row.actionClearanceCells,
                    row.resource,
                    row.payloadSha256,
                    row.aliases,
                    row.nonIntents,
                    row.confusables,
                    row.contentFacts,
                    row.semanticFingerprintSha256,
                    row.allowedRotations,
                    reviewedBlueprint);
            validateContentFacts(entry);
            return entry;
        } catch (CatalogFailure failure) {
            throw failure;
        } catch (RuntimeException invalid) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_entry_invalid");
        }
    }

    private static Map<SchematicCatalogEntry.RevisionKey, SchematicCatalogEntry> validateCrossRow(
            List<SchematicCatalogEntry> entries) {
        if (entries.isEmpty() || entries.size() > MAX_ENTRIES) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_entries_invalid");
        }
        LinkedHashMap<SchematicCatalogEntry.RevisionKey, SchematicCatalogEntry> byRevision = new LinkedHashMap<>();
        HashMap<String, SchematicCatalogEntry> fingerprints = new HashMap<>();
        HashMap<String, SchematicCatalogEntry> resources = new HashMap<>();
        HashMap<String, SchematicCatalogEntry> positiveTerms = new HashMap<>();
        HashSet<String> negativeTerms = new HashSet<>();
        HashSet<String> descriptions = new HashSet<>();
        HashSet<String> playerNameKeys = new HashSet<>();
        HashMap<String, SchematicCatalogEntry> familyDefaults = new HashMap<>();
        HashMap<String, SchematicCatalogEntry> familyVariants = new HashMap<>();
        for (SchematicCatalogEntry entry : entries) {
            if (byRevision.put(entry.revisionKey(), entry) != null
                    || fingerprints.put(entry.semanticFingerprintSha256(), entry) != null
                    || resources.put(entry.resource(), entry) != null) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_duplicate_revision");
            }
            if (!descriptions.add(SchematicCatalogEntry.normalizedMatchText(entry.description()))
                    || !descriptions.add(SchematicCatalogEntry.normalizedMatchText(
                    entry.shortDescriptions().inProgress()))
                    || !descriptions.add(SchematicCatalogEntry.normalizedMatchText(
                    entry.shortDescriptions().completed()))
                    || !playerNameKeys.add(entry.playerNameKey())) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_metadata_collision");
            }
            String familyVariant = entry.familyId() + "\u0000" + entry.variantId();
            if (entry.availableForNewBuild()
                    && familyVariants.put(familyVariant, entry) != null) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_duplicate_active_variant");
            }
            if (entry.availableForNewBuild() && entry.defaultVariant()
                    && familyDefaults.put(entry.familyId(), entry) != null) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_duplicate_family_default");
            }
            LinkedHashSet<String> positiveTermsForEntry = new LinkedHashSet<>();
            if (!positiveTermsForEntry.add(
                    SchematicCatalogEntry.normalizedMatchText(entry.canonicalName()))) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_positive_collision");
            }
            for (String alias : entry.aliases()) {
                if (!positiveTermsForEntry.add(SchematicCatalogEntry.normalizedMatchText(alias))) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_positive_collision");
                }
            }
            if (entry.availableForNewBuild() && entry.defaultVariant()) {
                positiveTermsForEntry.add(SchematicCatalogEntry.normalizedMatchText(entry.familyId()));
            }
            for (String term : positiveTermsForEntry) {
                if (positiveTerms.put(term, entry) != null) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_positive_collision");
                }
            }
            for (String term : entry.nonIntents()) {
                String normalized = SchematicCatalogEntry.normalizedMatchText(term);
                if (!negativeTerms.add(normalized) || positiveTerms.containsKey(normalized)) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_negative_collision");
                }
            }
            for (String term : entry.confusables()) {
                String normalized = SchematicCatalogEntry.normalizedMatchText(term);
                if (!negativeTerms.add(normalized) || positiveTerms.containsKey(normalized)) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_confusable_collision");
                }
            }
        }
        for (String term : positiveTerms.keySet()) {
            if (negativeTerms.contains(term)) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_term_collision");
            }
        }
        return Collections.unmodifiableMap(byRevision);
    }

    private static ParsedManifest parseManifest(String json) {
        final JsonObject root;
        try {
            JsonElement parsed = JsonParser.parseString(json);
            if (!parsed.isJsonObject()) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_root_invalid");
            }
            root = parsed.getAsJsonObject();
        } catch (CatalogFailure failure) {
            throw failure;
        } catch (RuntimeException malformed) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_json_invalid");
        }
        String contract;
        if (!root.keySet().equals(CONTRACT_ROOT_KEYS)) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_root_fields_invalid");
        }
        contract = parseGenerationContract(root.get("generationContract"));
        if (requireInt(root, "schemaVersion") != SCHEMA_VERSION) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_schema_invalid");
        }
        JsonArray entries = requireArray(root, "entries", MAX_ENTRIES);
        ArrayList<ParsedRow> rows = new ArrayList<>(entries.size());
        for (JsonElement element : entries) {
            if (!element.isJsonObject()) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_entry_shape_invalid");
            }
            rows.add(parseRow(element.getAsJsonObject()));
        }
        return new ParsedManifest(contract, rows);
    }

    private static String parseGenerationContract(JsonElement element) {
        if (element == null || element.isJsonNull()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_contract_invalid");
        }
        if (element.isJsonObject()) {
            JsonObject object = element.getAsJsonObject();
            Set<String> fields = Set.of("catalogId", "matchingPolicy");
            if (!object.keySet().equals(fields)) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_contract_fields_invalid");
            }
            String catalogId = boundedText(requireString(object, "catalogId"), "catalog_id");
            String matchingPolicy = boundedText(
                    requireString(object, "matchingPolicy"), "matching_policy");
            if (!CATALOG_ID.equals(catalogId) || !MATCHING_POLICY.equals(matchingPolicy)) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_contract_mismatch");
            }
            return boundedText(catalogId + "\u0000" + matchingPolicy, "catalog_contract");
        }
        throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_contract_invalid");
    }

    private static ParsedRow parseRow(JsonObject object) {
        if (!object.keySet().equals(ENTRY_KEYS)) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_entry_fields_invalid");
        }
        String schematicId = identifier(requireString(object, "schematicId"), "schematicId");
        String familyId = boundedIdentifier(requireString(object, "familyId"), "familyId");
        String variantId = boundedIdentifier(requireString(object, "variantId"), "variantId");
        boolean defaultVariant = requireBoolean(object, "defaultVariant");
        int semanticRevision = positiveInt(object, "semanticRevision");
        SchematicCatalogEntry.Availability availability;
        try {
            availability = SchematicCatalogEntry.Availability.valueOf(
                    requireString(object, "availability"));
        } catch (RuntimeException invalid) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_availability_invalid");
        }
        String canonicalName = prose(requireString(object, "canonicalName"), "canonicalName");
        String playerNameKey = translationKey(requireString(object, "playerNameKey"), "playerNameKey");
        String description = prose(requireString(object, "description"), "description");
        JsonObject descriptions = requireObject(object, "shortDescriptions");
        requireExactKeys(descriptions, SHORT_DESCRIPTION_KEYS, "catalog_short_descriptions_invalid");
        SchematicCatalogEntry.ShortDescriptions shortDescriptions =
                new SchematicCatalogEntry.ShortDescriptions(
                        prose(requireString(descriptions, "inProgress"), "in-progress description"),
                        prose(requireString(descriptions, "completed"), "completed description"));
        JsonObject descriptionKeys = requireObject(object, "shortDescriptionKeys");
        requireExactKeys(descriptionKeys, SHORT_DESCRIPTION_KEYS, "catalog_short_description_keys_invalid");
        SchematicCatalogEntry.ShortDescriptionKeys shortDescriptionKeys =
                new SchematicCatalogEntry.ShortDescriptionKeys(
                        translationKey(requireString(descriptionKeys, "inProgress"), "in-progress description key"),
                        translationKey(requireString(descriptionKeys, "completed"), "completed description key"));
        Dimensions dimensions = parseDimensions(requireObject(object, "dimensions"));
        String front = boundedText(requireString(object, "front"), "front").toUpperCase(Locale.ROOT);
        if (!Set.of("+X", "-X", "+Z", "-Z").contains(front)) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_front_invalid");
        }
        Point navigationAnchor = parsePoint(requireObject(object, "navigationAnchor"));
        List<Point> requiredAir = parsePointList(object, "requiredAirCells");
        List<Point> clearance = parsePointList(object, "actionClearanceCells");
        String resource = boundedText(requireString(object, "resource"), "resource").toLowerCase(Locale.ROOT);
        String payloadSha = digest(requireString(object, "payloadSha256"), "payloadSha256");
        List<String> aliases = parseTextList(object, "aliases");
        List<String> nonIntents = parseTextList(object, "nonIntents");
        List<String> confusables = parseTextList(object, "confusables");
        List<String> contentFacts = parseTextList(object, "contentFacts");
        String semanticFingerprint = digest(
                requireString(object, "semanticFingerprintSha256"), "semanticFingerprintSha256");
        Set<CardinalRotation> rotations = parseRotations(object, "allowedRotations");
        return new ParsedRow(
                schematicId, familyId, variantId, defaultVariant, semanticRevision, availability,
                canonicalName, playerNameKey, description, shortDescriptions, shortDescriptionKeys,
                dimensions, front, navigationAnchor, requiredAir, clearance, resource, payloadSha,
                aliases, nonIntents, confusables, contentFacts, semanticFingerprint, rotations);
    }

    private static Dimensions parseDimensions(JsonObject object) {
        requireExactKeys(object, DIMENSION_KEYS, "catalog_dimensions_fields_invalid");
        int width = positiveInt(object, "width");
        int height = positiveInt(object, "height");
        int depth = positiveInt(object, "depth");
        if (width > SchematicBlueprintValidator.MAX_DIMENSION
                || height > SchematicBlueprintValidator.MAX_DIMENSION
                || depth > SchematicBlueprintValidator.MAX_DIMENSION) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_dimensions_too_large");
        }
        try {
            if (Math.multiplyExact(Math.multiplyExact((long) width, height), depth)
                    > SchematicBlueprintValidator.MAX_VOLUME) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_volume_too_large");
            }
        } catch (ArithmeticException overflow) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_volume_too_large");
        }
        return new Dimensions(width, height, depth);
    }

    private static Point parsePoint(JsonObject object) {
        requireExactKeys(object, POINT_KEYS, "catalog_point_fields_invalid");
        return new Point(requireInt(object, "x"), requireInt(object, "y"), requireInt(object, "z"));
    }

    private static List<Point> parsePointList(JsonObject parent, String key) {
        JsonArray array = requireArray(parent, key, SchematicBlueprintValidator.MAX_AIR_CELLS);
        ArrayList<Point> points = new ArrayList<>(array.size());
        HashSet<Point> seen = new HashSet<>();
        for (JsonElement element : array) {
            if (!element.isJsonObject()) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_point_invalid");
            }
            Point point = parsePoint(element.getAsJsonObject());
            if (!seen.add(point)) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_duplicate_point");
            }
            points.add(point);
        }
        return List.copyOf(points);
    }

    private static List<String> parseTextList(JsonObject parent, String key) {
        JsonArray array = requireArray(parent, key, MAX_ARRAY_ENTRIES);
        ArrayList<String> values = new ArrayList<>(array.size());
        HashSet<String> normalized = new HashSet<>();
        for (JsonElement element : array) {
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_text_list_invalid");
            }
            String value = prose(element.getAsString(), key);
            String normalizedValue = SchematicCatalogEntry.normalizedMatchText(value);
            if (!normalized.add(normalizedValue)) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_text_collision");
            }
            values.add(value);
        }
        return List.copyOf(values);
    }

    private static Set<CardinalRotation> parseRotations(JsonObject parent, String key) {
        JsonArray array = requireArray(parent, key, 4);
        EnumSet<CardinalRotation> rotations = EnumSet.noneOf(CardinalRotation.class);
        for (JsonElement element : array) {
            if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_rotation_invalid");
            }
            try {
                if (!rotations.add(CardinalRotation.valueOf(element.getAsString()))) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_rotation_duplicate");
                }
            } catch (IllegalArgumentException invalid) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_rotation_invalid");
            }
        }
        if (rotations.isEmpty()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_rotation_empty");
        }
        return Collections.unmodifiableSet(EnumSet.copyOf(rotations));
    }

    private static void validateContentFacts(SchematicCatalogEntry entry) {
        Map<String, Integer> blockCounts = new HashMap<>();
        Set<Integer> layers = new HashSet<>();
        Point enchantingTable = null;
        for (Cell cell : entry.blueprint().cells()) {
            blockCounts.merge(cell.blockId(), 1, Integer::sum);
            layers.add(cell.position().y());
            if ("minecraft:enchanting_table".equals(cell.blockId())) {
                if (enchantingTable != null) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID,
                            "catalog_content_fact_mismatch");
                }
                enchantingTable = cell.position();
            }
        }
        int enchantingPower = enchantingPower(entry, enchantingTable);
        for (String fact : entry.contentFacts()) {
            String normalized = SchematicCatalogEntry.normalizedMatchText(fact);
            Matcher matcher = COUNT_FACT.matcher(normalized);
            if (matcher.matches()) {
                int count = parseCount(matcher.group(1));
                String noun = matcher.group(2);
                if (noun.contains("bookshelf") || noun.contains("bookshelves")) {
                    requireFactCount(blockCounts, "minecraft:bookshelf", count);
                } else if (noun.contains("enchanting table")) {
                    requireFactCount(blockCounts, "minecraft:enchanting_table", count);
                } else if (noun.contains("construction layer")) {
                    if (layers.size() != count) {
                        throw new CatalogFailure(CatalogState.CATALOG_INVALID,
                                "catalog_content_fact_mismatch");
                    }
                } else {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID,
                            "catalog_content_fact_unrecognized");
                }
                continue;
            }
            matcher = ENCHANTING_POWER_FACT.matcher(normalized);
            if (matcher.matches()) {
                if (enchantingPower != Integer.parseInt(matcher.group(1))) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID,
                            "catalog_content_fact_mismatch");
                }
                continue;
            }
            matcher = ENCHANTING_LEVEL_FACT.matcher(normalized);
            if (matcher.matches()) {
                int level = Integer.parseInt(matcher.group(1));
                if (level != 30 || enchantingPower < 15) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID,
                            "catalog_content_fact_mismatch");
                }
                continue;
            }
            throw new CatalogFailure(CatalogState.CATALOG_INVALID,
                    "catalog_content_fact_unrecognized");
        }
    }

    private static int enchantingPower(SchematicCatalogEntry entry, Point table) {
        if (table == null) return 0;
        Set<Point> requiredAir = new HashSet<>(entry.requiredAirCells());
        int power = 0;
        for (Cell cell : entry.blueprint().cells()) {
            if (!"minecraft:bookshelf".equals(cell.blockId())) continue;
            int dx = cell.position().x() - table.x();
            int dy = cell.position().y() - table.y();
            int dz = cell.position().z() - table.z();
            if ((dy == 0 || dy == 1)
                    && (Math.abs(dx) == 2 || Math.abs(dz) == 2)
                    && requiredAir.contains(new Point(
                    table.x() + dx / 2, table.y() + dy, table.z() + dz / 2))) {
                power++;
            }
        }
        return power;
    }

    private static int parseCount(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return switch (value) {
                case "one" -> 1;
                case "two" -> 2;
                case "three" -> 3;
                case "four" -> 4;
                case "five" -> 5;
                case "six" -> 6;
                case "seven" -> 7;
                case "eight" -> 8;
                case "nine" -> 9;
                case "ten" -> 10;
                case "fifteen" -> 15;
                default -> 0;
            };
        }
    }

    private static void requireFactCount(Map<String, Integer> counts, String blockId, int expected) {
        if (!Integer.valueOf(expected).equals(counts.get(blockId))) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_content_fact_mismatch");
        }
    }

    /**
     * Authenticates the candidate against the exact reviewed release and its packaged policy
     * inputs.  Resource-pack resources are untrusted overlays; a coherent overlay is still
     * rejected unless every byte and every revision is in the approved digest set.
     */
    private static void validateApprovedAuthority(
            ResourceManager resourceManager, ParsedManifest manifest, byte[] manifestBytes) {
        if (!APPROVED_CATALOG_SHA256.equals(sha256Hex(manifestBytes))) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
        }
        byte[] ledgerBytes = readAuthorityBytes(resourceManager, PUBLISHED_REVISIONS_RESOURCE);
        if (!APPROVED_LEDGER_SHA256.equals(sha256Hex(ledgerBytes))) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
        }
        ApprovedLedger ledger = parseLedger(decodeBoundedUtf8(ledgerBytes));
        if (ledger.schemaVersion != SCHEMA_VERSION
                || ledger.releaseSequence != APPROVED_RELEASE_SEQUENCE
                || !APPROVED_PARENT_LEDGER_SHA256.equals(ledger.parentLedgerSha256)) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
        }

        requireAuthorityDigest(resourceManager, BLOCK_ENTITY_POLICY_RESOURCE,
                APPROVED_BLOCK_ENTITY_POLICY_SHA256);
        requireAuthorityDigest(resourceManager, PLACEMENT_POLICY_RESOURCE,
                APPROVED_PLACEMENT_POLICY_SHA256);
        requireAuthorityDigest(resourceManager, BLUEPRINT_VECTORS_RESOURCE,
                APPROVED_BLUEPRINT_VECTORS_SHA256);
        if (!APPROVED_NORMALIZER_SHA256.equals(BlockEntityPayloadBridge.normalizerDigest())) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
        }

        Map<String, LedgerRevision> revisions = new HashMap<>();
        for (LedgerRevision revision : ledger.revisions) {
            String key = revision.schematicId + "\u0000" + revision.semanticRevision;
            if (revisions.put(key, revision) != null) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
            }
            if (!APPROVED_REVIEW_EVIDENCE_SHA256.contains(revision.reviewEvidenceSha256)) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
            }
        }
        if (manifest.rows.size() != revisions.size()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
        }
        for (ParsedRow row : manifest.rows) {
            LedgerRevision revision = revisions.get(row.schematicId + "\u0000" + row.semanticRevision);
            if (revision == null
                    || !revision.semanticFingerprintSha256.equals(row.semanticFingerprintSha256)
                    || !revision.reviewEvidenceSha256.matches(DIGEST.pattern())
                    || !revision.retainedTranslationKeys.equals(List.of(
                            row.playerNameKey,
                            row.shortDescriptionKeys.inProgress(),
                            row.shortDescriptionKeys.completed()))) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
            }
            LedgerLine line = revision.minecraftLines.get("1.21.1");
            if (line == null || !line.resource.equals(row.resource)
                    || !line.payloadSha256.equals(row.payloadSha256)) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
            }
        }
    }

    private static void requireAuthorityDigest(
            ResourceManager resourceManager, ResourceLocation resource, String expectedDigest) {
        byte[] bytes = readAuthorityBytes(resourceManager, resource);
        if (!expectedDigest.equals(sha256Hex(bytes))) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
        }
    }

    private static byte[] readAuthorityBytes(ResourceManager resourceManager, ResourceLocation resource) {
        Optional<Resource> found;
        try {
            found = resourceManager.getResource(resource);
        } catch (RuntimeException unavailable) {
            throw new CatalogFailure(CatalogState.CATALOG_UNAVAILABLE, "catalog_authority_unavailable");
        }
        if (found == null || found.isEmpty()) {
            throw new CatalogFailure(CatalogState.CATALOG_UNAVAILABLE, "catalog_authority_unavailable");
        }
        try (InputStream input = found.get().open()) {
            return readBoundedBytes(input, MAX_AUTHORITY_BYTES);
        } catch (IOException unavailable) {
            throw new CatalogFailure(CatalogState.CATALOG_UNAVAILABLE, "catalog_authority_unavailable");
        }
    }

    private static ApprovedLedger parseLedger(String json) {
        final JsonObject root;
        try {
            JsonElement parsed = JsonParser.parseString(json);
            if (!parsed.isJsonObject()) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
            }
            root = parsed.getAsJsonObject();
        } catch (CatalogFailure failure) {
            throw failure;
        } catch (RuntimeException malformed) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
        }
        requireExactKeys(root, LEDGER_ROOT_KEYS, "catalog_authority_invalid");
        int schemaVersion = requireInt(root, "schemaVersion");
        int releaseSequence = requireInt(root, "catalogReleaseSequence");
        String parentLedgerSha256 = digest(requireString(root, "parentLedgerSha256"), "parent ledger");
        JsonArray rows = requireArray(root, "revisions", MAX_ENTRIES);
        if (rows.isEmpty()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
        }
        ArrayList<LedgerRevision> revisions = new ArrayList<>(rows.size());
        for (JsonElement element : rows) {
            if (!element.isJsonObject()) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
            }
            JsonObject object = element.getAsJsonObject();
            requireExactKeys(object, LEDGER_REVISION_KEYS, "catalog_authority_invalid");
            String schematicId = identifier(requireString(object, "schematicId"), "ledger schematic id");
            int semanticRevision = positiveInt(object, "semanticRevision");
            String semanticFingerprintSha256 = digest(
                    requireString(object, "semanticFingerprintSha256"), "ledger fingerprint");
            String reviewEvidenceSha256 = digest(
                    requireString(object, "reviewEvidenceSha256"), "ledger review evidence");
            JsonArray retained = requireArray(object, "retainedTranslationKeys", MAX_ARRAY_ENTRIES);
            ArrayList<String> retainedKeys = new ArrayList<>(retained.size());
            for (JsonElement key : retained) {
                if (!key.isJsonPrimitive() || !key.getAsJsonPrimitive().isString()) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
                }
                retainedKeys.add(translationKey(key.getAsString(), "ledger translation key"));
            }
            if (retainedKeys.size() != 3) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
            }
            JsonObject linesObject = requireObject(object, "minecraftLines");
            if (!linesObject.keySet().equals(LEDGER_MINECRAFT_LINES)) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
            }
            HashMap<String, LedgerLine> lines = new HashMap<>();
            for (String minecraftLine : LEDGER_MINECRAFT_LINES) {
                JsonObject line = requireObject(linesObject, minecraftLine);
                requireExactKeys(line, LEDGER_LINE_KEYS, "catalog_authority_invalid");
                String resource = boundedText(requireString(line, "resource"), "ledger resource")
                        .toLowerCase(Locale.ROOT);
                try {
                    if (ResourceLocation.tryParse(resource) == null) {
                        throw new IllegalArgumentException("invalid resource location");
                    }
                } catch (RuntimeException invalid) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
                }
                String expectedPrefix = "1.20.1".equals(minecraftLine)
                        ? "playerengine:structures/" : "playerengine:structure/";
                if (!resource.startsWith(expectedPrefix) || !resource.endsWith(".nbt")) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
                }
                lines.put(minecraftLine, new LedgerLine(
                        resource, digest(requireString(line, "payloadSha256"), "ledger payload")));
            }
            revisions.add(new LedgerRevision(
                    schematicId, semanticRevision, semanticFingerprintSha256,
                    reviewEvidenceSha256, List.copyOf(retainedKeys), Map.copyOf(lines)));
        }
        return new ApprovedLedger(
                schemaVersion, releaseSequence, parentLedgerSha256, List.copyOf(revisions));
    }

    private static Set<String> exactResourceSet(ResourceManager manager) {
        try {
            Map<ResourceLocation, Resource> resources = manager.listResources(
                    "structure", location -> "playerengine".equals(location.getNamespace())
                            && location.getPath().startsWith(BoundedStructureResourceLoader.STRUCTURE_PATH_PREFIX)
                            && location.getPath().endsWith(BoundedStructureResourceLoader.STRUCTURE_SUFFIX));
            if (resources == null) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_resources_unavailable");
            }
            HashSet<String> result = new HashSet<>();
            for (ResourceLocation location : resources.keySet()) {
                if (!result.add(location.toString())) {
                    throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_duplicate_resource");
                }
            }
            return result;
        } catch (CatalogFailure failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_resources_unavailable");
        }
    }

    private static String generationDigest(String contract, List<SchematicCatalogEntry> entries) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            update(digest, "playerengine:schematic-catalog-generation-v1");
            update(digest, contract);
            ArrayList<SchematicCatalogEntry> sorted = new ArrayList<>(entries);
            sorted.sort(Comparator.comparing(entry -> entry.revisionKey().stableId()));
            for (SchematicCatalogEntry entry : sorted) {
                update(digest, entry.revisionKey().stableId());
                update(digest, entry.familyId());
                update(digest, entry.variantId());
                update(digest, entry.availability().name());
                update(digest, entry.canonicalName());
                update(digest, entry.playerNameKey());
                update(digest, entry.description());
                update(digest, entry.resource());
                update(digest, entry.payloadSha256());
                update(digest, entry.front());
                writePointDigest(digest, entry.dimensions().width(), entry.dimensions().height(), entry.dimensions().depth());
                writePointDigest(digest, entry.navigationAnchor());
                for (Point point : entry.requiredAirCells()) writePointDigest(digest, point);
                for (Point point : entry.actionClearanceCells()) writePointDigest(digest, point);
                for (String value : entry.aliases()) update(digest, value);
                for (String value : entry.nonIntents()) update(digest, value);
                for (String value : entry.confusables()) update(digest, value);
                for (String value : entry.contentFacts()) update(digest, value);
                for (CardinalRotation rotation : entry.allowedRotations()) update(digest, rotation.name());
                digest.update(SchematicBlueprintCodec.canonicalBytes(entry.blueprint()));
            }
            return toHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_generation_failed");
        }
    }

    private static void writePointDigest(MessageDigest digest, Point point) {
        writePointDigest(digest, point.x(), point.y(), point.z());
    }

    private static void writePointDigest(MessageDigest digest, int x, int y, int z) {
        digest.update(ByteBuffer.allocate(12).putInt(x).putInt(y).putInt(z).array());
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = Normalizer.normalize(value, Normalizer.Form.NFC).getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static double nearestNegativeSimilarity(
            List<SchematicCatalogEntry> entries, String query) {
        double best = 0.0d;
        for (SchematicCatalogEntry candidate : entries) {
            for (String value : candidate.nonIntents()) {
                best = Math.max(best, ngramSimilarity(query,
                        SchematicCatalogEntry.normalizedMatchText(value), 4));
            }
            for (String value : candidate.confusables()) {
                best = Math.max(best, ngramSimilarity(query,
                        SchematicCatalogEntry.normalizedMatchText(value), 4));
            }
        }
        return best;
    }

    private static double ngramSimilarity(String left, String right, int n) {
        Set<String> leftNgrams = ngrams(left, n);
        Set<String> rightNgrams = ngrams(right, n);
        if (leftNgrams.isEmpty() || rightNgrams.isEmpty()) return 0.0d;
        int intersection = 0;
        for (String value : leftNgrams) if (rightNgrams.contains(value)) intersection++;
        return (double) intersection / (leftNgrams.size() + rightNgrams.size() - intersection);
    }

    private static Set<String> ngrams(String value, int n) {
        if (value.length() < n) return value.isEmpty() ? Set.of() : Set.of(value);
        HashSet<String> result = new HashSet<>();
        for (int index = 0; index <= value.length() - n; index++) {
            result.add(value.substring(index, index + n));
        }
        return result;
    }

    private CatalogOutcome publish(
            CatalogState state,
            String reason,
            List<SchematicCatalogEntry> entries,
            Map<SchematicCatalogEntry.RevisionKey, SchematicCatalogEntry> byRevision,
            String generation) {
        CatalogSnapshot next = new CatalogSnapshot(
                state,
                generation,
                List.copyOf(entries),
                Map.copyOf(byRevision));
        snapshot = next;
        return new CatalogOutcome(next.state, next.generation, reason, next.entries.size());
    }

    private static MatchResult noMatch(CatalogSnapshot snapshot, String reason) {
        return new MatchResult(MatchKind.NO_MATCH, null, 0.0d, 0.0d, snapshot.generation, reason);
    }

    private static byte[] readBoundedBytes(InputStream input) throws IOException {
        return readBoundedBytes(input, MAX_CATALOG_BYTES);
    }

    private static byte[] readBoundedBytes(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8 * 1024];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (read > maximum - total) {
                throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_too_large");
            }
            bytes.write(buffer, 0, read);
            total += read;
        }
        return bytes.toByteArray();
    }

    private static String decodeBoundedUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException malformed) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_encoding_invalid");
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return toHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_authority_invalid");
        }
    }

    private static String requireString(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isString()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_string_invalid");
        }
        return element.getAsString();
    }

    private static boolean requireBoolean(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isBoolean()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_boolean_invalid");
        }
        return element.getAsBoolean();
    }

    private static int requireInt(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isNumber()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_integer_invalid");
        }
        try {
            String value = element.getAsString();
            if (!value.matches("-?(0|[1-9][0-9]*)")) {
                throw new NumberFormatException();
            }
            return Integer.parseInt(value);
        } catch (NumberFormatException invalid) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_integer_invalid");
        }
    }

    private static int positiveInt(JsonObject object, String key) {
        int value = requireInt(object, key);
        if (value <= 0) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_integer_non_positive");
        }
        return value;
    }

    private static JsonObject requireObject(JsonObject object, String key) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonObject()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_object_invalid");
        }
        return element.getAsJsonObject();
    }

    private static JsonArray requireArray(JsonObject object, String key, int maximum) {
        JsonElement element = object.get(key);
        if (element == null || !element.isJsonArray()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_array_invalid");
        }
        JsonArray array = element.getAsJsonArray();
        if (array.size() > maximum) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_array_too_large");
        }
        return array;
    }

    private static void requireExactKeys(JsonObject object, Set<String> expected, String reason) {
        if (!object.keySet().equals(expected)) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, reason);
        }
    }

    private static String identifier(String value, String label) {
        String normalized = boundedIdentifier(value, label);
        if (!normalized.matches("[a-z0-9_.-]+(?:/[a-z0-9_.-]+)*")) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_identifier_invalid");
        }
        return normalized;
    }

    private static String boundedIdentifier(String value, String label) {
        String normalized = boundedText(value, label).toLowerCase(Locale.ROOT);
        if (normalized.length() > MAX_FAMILY_CHARS) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_identifier_too_large");
        }
        return normalized;
    }

    private static String translationKey(String value, String label) {
        String normalized = boundedText(value, label);
        if (!normalized.matches("[a-z0-9_.-]+")) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_translation_key_invalid");
        }
        return normalized;
    }

    private static String prose(String value, String label) {
        String normalized = boundedText(value, label).replaceAll("\\s+", " ");
        String match = SchematicCatalogEntry.normalizedMatchText(normalized);
        if (match.isEmpty() || GENERIC_PROSE.contains(match)) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_prose_invalid");
        }
        return normalized;
    }

    private static String boundedText(String value, String label) {
        if (value == null) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_text_invalid");
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC).strip();
        if (normalized.isEmpty() || normalized.length() > MAX_STRING_CHARS) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_text_invalid");
        }
        return normalized;
    }

    private static String digest(String value, String label) {
        String normalized = boundedText(value, label).toLowerCase(Locale.ROOT);
        if (!DIGEST.matcher(normalized).matches()) {
            throw new CatalogFailure(CatalogState.CATALOG_INVALID, "catalog_digest_invalid");
        }
        return normalized;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte part : bytes) {
            value.append(Character.forDigit((part >>> 4) & 0x0f, 16));
            value.append(Character.forDigit(part & 0x0f, 16));
        }
        return value.toString();
    }

    private record ParsedManifest(String contract, List<ParsedRow> rows) {
    }

    private record ApprovedLedger(
            int schemaVersion,
            int releaseSequence,
            String parentLedgerSha256,
            List<LedgerRevision> revisions) {
    }

    private record LedgerRevision(
            String schematicId,
            int semanticRevision,
            String semanticFingerprintSha256,
            String reviewEvidenceSha256,
            List<String> retainedTranslationKeys,
            Map<String, LedgerLine> minecraftLines) {
    }

    private record LedgerLine(String resource, String payloadSha256) {
    }

    private record ParsedRow(
            String schematicId,
            String familyId,
            String variantId,
            boolean defaultVariant,
            int semanticRevision,
            SchematicCatalogEntry.Availability availability,
            String canonicalName,
            String playerNameKey,
            String description,
            SchematicCatalogEntry.ShortDescriptions shortDescriptions,
            SchematicCatalogEntry.ShortDescriptionKeys shortDescriptionKeys,
            Dimensions dimensions,
            String front,
            Point navigationAnchor,
            List<Point> requiredAirCells,
            List<Point> actionClearanceCells,
            String resource,
            String payloadSha256,
            List<String> aliases,
            List<String> nonIntents,
            List<String> confusables,
            List<String> contentFacts,
            String semanticFingerprintSha256,
            Set<CardinalRotation> allowedRotations) {
    }

    private record ScoredEntry(SchematicCatalogEntry entry, double score) {
    }

    record CandidateScore(String id, double score) {
    }

    record CandidateDecision(MatchKind kind, String candidateId, double score, double runnerUpScore) {
    }

    record ExactCandidate(
            String id, String canonicalName, String familyId, boolean defaultVariant, List<String> aliases) {
        ExactCandidate {
            id = id == null ? "" : id;
            canonicalName = canonicalName == null ? "" : canonicalName;
            familyId = familyId == null ? "" : familyId;
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
        }
    }

    record ExactMatch(MatchKind kind, String id, String reason) {
        boolean matched() {
            return kind == MatchKind.EXACT_CANONICAL
                    || kind == MatchKind.EXACT_ALIAS
                    || kind == MatchKind.FAMILY_DEFAULT;
        }

        private static ExactMatch none() {
            return new ExactMatch(null, "", "");
        }
    }

    record MatchCandidate(
            String id,
            String canonicalName,
            String familyId,
            String variantId,
            List<String> aliases,
            String description,
            List<String> contentFacts) {
        MatchCandidate {
            id = id == null ? "" : id;
            canonicalName = canonicalName == null ? "" : canonicalName;
            familyId = familyId == null ? "" : familyId;
            variantId = variantId == null ? "" : variantId;
            aliases = aliases == null ? List.of() : List.copyOf(aliases);
            description = description == null ? "" : description;
            contentFacts = contentFacts == null ? List.of() : List.copyOf(contentFacts);
        }

        List<String> evidenceFields() {
            ArrayList<String> fields = new ArrayList<>(4 + aliases.size() + contentFacts.size());
            fields.add(canonicalName);
            fields.add(familyId);
            fields.add(variantId);
            fields.addAll(aliases);
            fields.add(description);
            fields.addAll(contentFacts);
            return List.copyOf(fields);
        }
    }

    private static final class CatalogSnapshot {
        private final CatalogState state;
        private final String generation;
        private final List<SchematicCatalogEntry> entries;
        private final Map<SchematicCatalogEntry.RevisionKey, SchematicCatalogEntry> byRevision;
        private final Map<String, SchematicCatalogEntry> positiveById;
        private final List<ExactCandidate> exactCandidates;
        private final List<MatchCandidate> positiveCandidates;

        private CatalogSnapshot(
                CatalogState state,
                String generation,
                List<SchematicCatalogEntry> entries,
                Map<SchematicCatalogEntry.RevisionKey, SchematicCatalogEntry> byRevision) {
            this.state = state;
            this.generation = generation == null ? "" : generation;
            this.entries = List.copyOf(entries);
            this.byRevision = Map.copyOf(byRevision);
            LinkedHashMap<String, SchematicCatalogEntry> byId = new LinkedHashMap<>();
            ArrayList<ExactCandidate> exact = new ArrayList<>();
            ArrayList<MatchCandidate> candidates = new ArrayList<>();
            for (SchematicCatalogEntry entry : this.entries) {
                if (!entry.availableForNewBuild()) continue;
                String id = entry.revisionKey().stableId();
                byId.put(id, entry);
                exact.add(new ExactCandidate(
                        id, entry.canonicalName(), entry.familyId(), entry.defaultVariant(), entry.aliases()));
                candidates.add(new MatchCandidate(
                        id,
                        entry.canonicalName(),
                        entry.familyId(),
                        entry.variantId(),
                        entry.aliases(),
                        entry.description(),
                        entry.contentFacts()));
            }
            this.positiveById = Map.copyOf(byId);
            this.exactCandidates = List.copyOf(exact);
            this.positiveCandidates = List.copyOf(candidates);
        }

        private List<ScoredEntry> rank(String query) {
            if (positiveById.isEmpty()) return List.of();
            ArrayList<ScoredEntry> ranked = new ArrayList<>();
            // ponytail: O(entries x bounded fields/tokens) is capped at MAX_ENTRIES; revisit ANN only if that cap changes.
            for (CandidateScore score : rankCandidates(query, positiveCandidates)) {
                SchematicCatalogEntry entry = positiveById.get(score.id());
                if (entry != null && Double.isFinite(score.score()) && score.score() >= 0.0d) {
                    ranked.add(new ScoredEntry(entry, score.score()));
                }
            }
            return List.copyOf(ranked);
        }

        private static CatalogSnapshot unavailable(CatalogState state, String reason) {
            return new CatalogSnapshot(state, "", List.of(), Map.of());
        }
    }

    private static final class CatalogFailure extends RuntimeException {
        private final CatalogState state;
        private final String reason;

        private CatalogFailure(CatalogState state, String reason) {
            this.state = state;
            this.reason = reason;
        }
    }
}
