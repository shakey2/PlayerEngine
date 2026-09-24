package com.player2.playerengine.retrieval.locale;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import com.player2.playerengine.retrieval.ComposedToolRetriever;
import com.player2.playerengine.retrieval.RetrievalConfidence;
import com.player2.playerengine.retrieval.RetrievalConfidenceThresholds;
import com.player2.playerengine.retrieval.RetrievalEvidenceKind;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.RetrievalHit;
import com.player2.playerengine.retrieval.RetrievalPromptCacheKey;
import com.player2.playerengine.retrieval.RetrievalResult;
import com.player2.playerengine.retrieval.RetrievalTurnCoordinator;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;
import com.player2.playerengine.retrieval.SeedToolMetadata;
import com.player2.playerengine.retrieval.ToolMetadataRegistry;
import com.player2.playerengine.retrieval.ToolDocument;
import com.player2.playerengine.retrieval.ToolRetriever;
import com.player2.playerengine.retrieval.learning.LearnedAliasIndex;
import com.player2.playerengine.retrieval.learning.LearnedAliasIndexCache;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Deterministic production-lane acceptance checks backed by the shipped schema-v2 packs. */
public final class LocalizedToolRetrieverSelfTest {
    private static final String FIXTURE_ROOT =
            "data/playerengine/command_retrieval/v2/fixtures/";
    private static final String TEST_HASH =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static volatile ToolRetriever english;
    private static volatile ProductionLocaleCatalogLoader.LoadResult loaded;

    private LocalizedToolRetrieverSelfTest() {}

    public static void runAll() {
        english = ToolRetriever.buildInMemory(
                ToolMetadataRegistry.create(SeedToolMetadata.retrievable()));
        loaded = requireAllProductionPacks();
        genericToolDocumentsRemainNeutral();
        englishDelegationIsByteStable();
        englishSchematicResumeRoutesDeterministically();
        englishLearningIsPreservedAndFallbackIsFenced();
        admittedAliasCoverageUsesAnalyzedEvidence();
        parameterOnlyReviewedSlotEvidence();
        allAuthoredAndHeldOutPositives();
        arabicPoliteMiningRemainsConservative();
        productionFixtureIsolationChecks();
        sameKeyDifferentLocaleAuthority();
        genericTokenOwnerCutoffIsDeterministic();
        localizedEnglishSparseFallbackIsPreserved();
        normativeFusionVectors();
        slotOnlyCannotEmitCandidate();
        productionAmbiguityCannotPromoteForbiddenIntent();
        missingCuratedIndexFallsBackBeforePublication();
        learnedCannotDisplaceExact();
        boundedPerformanceAndNPlusOneEviction();
        sealedMissingCuratedIndexCannotMixEnglishHits();
    }

    public static void genericToolDocumentsRemainNeutral() {
        ToolDocument generic = new ToolDocument(
                "memory:test-node", "test", "memory content", "memory",
                List.of("example"), List.of("alias"), List.of("memory"));
        if (generic.sourceIntentRevision() != 0 || !generic.canonicalContractHash().isEmpty()) {
            throw new AssertionError("non-command retrieval document acquired a command intent identity");
        }
    }

    public static void englishDelegationIsByteStable() {
        String query = "gather logs";
        RetrievalResult expected = english.retrieveWithConfidence(
                query, 4, null, RetrievalConfidenceThresholds.defaults());
        for (boolean killSwitch : List.of(false, true)) {
            RetrievalTurnSnapshot snapshot = RetrievalTurnSnapshot.available(
                    UUID.nameUUIDFromBytes(("english-" + killSwitch).getBytes(StandardCharsets.UTF_8)),
                    SupportedCommandLocales.EN_US, SupportedCommandLocales.EN_US,
                    RetrievalPromptCacheKey.EMPTY_HASH,
                    CanonicalCommandContracts.canonicalCommandSetHash(), 0, killSwitch);
            RetrievalResult actual = new ComposedToolRetriever(english, null, null, snapshot)
                    .retrieveWithConfidence(query, 4, null, RetrievalConfidenceThresholds.defaults(), snapshot);
            assertSameResult(expected, actual, "English delegation changed with killSwitch=" + killSwitch);
            for (RetrievalHit hit : actual.hits()) {
                if (hit.evidenceKind() != RetrievalEvidenceKind.CANONICAL_SPARSE) {
                    throw new AssertionError("English retrieval emitted localized evidence");
                }
            }
        }
    }

    public static void englishSchematicResumeRoutesDeterministically() {
        List<RetrievalHit> schematic = english.retrieve(
                "resume the saved unfinished enchanting station", 5);
        if (schematic.isEmpty() || !"repair_structure".equals(schematic.get(0).toolId())) {
            throw new AssertionError("saved schematic resume did not route to repair_structure");
        }
        List<RetrievalHit> farm = english.retrieve("resume the unfinished farm", 5);
        if (farm.isEmpty() || !"setup_farm".equals(farm.get(0).toolId())) {
            throw new AssertionError("unfinished farm resume was confused with schematic repair");
        }
    }

    public static void englishLearningIsPreservedAndFallbackIsFenced() {
        UUID owner = owner("english-learned");
        String learnedPhrase = "zqxv qlmn prst";
        String learnedId = "deposit";
        LearnedAliasIndex learned = LearnedAliasIndex.create(owner, SupportedCommandLocales.EN_US, 3, List.of(
                new LearnedAliasIndex.Entry(owner, SupportedCommandLocales.EN_US, learnedId,
                        List.of(learnedPhrase))));
        RetrievalTurnSnapshot ordinary = RetrievalTurnSnapshot.available(
                owner, SupportedCommandLocales.EN_US, SupportedCommandLocales.EN_US,
                RetrievalPromptCacheKey.EMPTY_HASH, CanonicalCommandContracts.canonicalCommandSetHash(), 3, false);
        RetrievalResult learnedResult = new ComposedToolRetriever(english, null, learned, ordinary)
                .retrieveWithConfidence(learnedPhrase, 5, null,
                        RetrievalConfidenceThresholds.defaults(), ordinary);
        RetrievalHit learnedTop = requireTop(learnedResult, learnedId, "ordinary English learned alias");
        if (learnedTop.evidenceKind() != RetrievalEvidenceKind.LEARNED
                || !learnedResult.confidence().weak()
                || !RetrievalConfidence.REASON_LEARNED_ONLY.equals(learnedResult.confidence().reason())) {
            throw new AssertionError("ordinary English learned lane lost its weak-authority fence");
        }

        RetrievalTurnSnapshot fallback = RetrievalTurnSnapshot.withEnglishFallback(
                owner, "fr_fr", RetrievalFailureReason.PACK_UNAVAILABLE.code(),
                CanonicalCommandContracts.canonicalCommandSetHash(), 3, false);
        RetrievalResult fenced = new ComposedToolRetriever(english, null, learned, fallback)
                .retrieveWithConfidence(learnedPhrase, 5, null,
                        RetrievalConfidenceThresholds.defaults(), fallback);
        if (fenced.hits().stream().anyMatch(hit -> learnedId.equals(hit.toolId())
                && hit.evidenceKind() == RetrievalEvidenceKind.LEARNED)) {
            throw new AssertionError("localized English fallback retrieved an ordinary English learned alias");
        }
    }

    public static void allAuthoredAndHeldOutPositives() {
        for (String locale : SupportedCommandLocales.nonEnglish()) {
            LocalizedAliasIndex index = loaded.index(locale);
            ComposedToolRetriever service = service(locale, owner(locale), index, null, 0);
            CommandLocaleNormalizationProfiles.Profile profile = profile(locale);
            for (Map.Entry<String, RetrievalLocaleCatalog.V2CommandRow> entry
                    : index.commands().entrySet()) {
                String expectedId = entry.getKey();
                RetrievalLocaleCatalog.V2CommandRow row = entry.getValue();
                for (RetrievalLocaleCatalog.V2Phrase phrase : row.aliases()) {
                    for (String query : phraseQueries(profile, phrase)) {
                        RetrievalResult result = service.retrieveWithConfidence(
                                query, 5, null, RetrievalConfidenceThresholds.defaults());
                        RetrievalHit top = requireTop(result, expectedId,
                                locale + " authored alias: " + query);
                        if (!top.exactAuthority()
                                || top.evidenceKind() != RetrievalEvidenceKind.CURATED_EXACT
                                || Math.abs(top.score() - 0.95) > 1.0e-12
                                || !RetrievalConfidence.REASON_CURATED_EXACT.equals(
                                        result.confidence().reason())) {
                            throw new AssertionError(locale + " authored alias lost exact authority: " + query);
                        }
                    }
                }
                for (RetrievalLocaleCatalog.V2Phrase phrase : row.glosses()) {
                    for (String query : phraseQueries(profile, phrase)) {
                        List<String> ranked = index.rankedGlosses(query, 1);
                        if (ranked.isEmpty() || !expectedId.equals(ranked.get(0))) {
                            throw new AssertionError(locale + " authored gloss was not indexed for " + expectedId);
                        }
                    }
                }
                for (RetrievalLocaleCatalog.V2Slot slot : row.slots()) {
                    for (RetrievalLocaleCatalog.V2Phrase phrase : slot.terms()) {
                        for (String query : phraseQueries(profile, phrase)) {
                            List<String> ranked = index.rankedSlots(query, Set.of(expectedId), 1);
                            if (ranked.isEmpty() || !expectedId.equals(ranked.get(0))) {
                                throw new AssertionError(locale + " authored slot term was not indexed for " + expectedId);
                            }
                        }
                    }
                }
            }
        }

        JsonArray cases = fixture("retrieval-positive.json").getAsJsonArray("cases");
        if (cases.size() < SupportedCommandLocales.nonEnglish().size()) {
            throw new AssertionError("held-out positives do not cover every production locale");
        }
        Set<String> covered = new LinkedHashSet<>();
        ArrayList<String> heldOutFailures = new ArrayList<>();
        int heldOutFailureCount = 0;
        for (var element : cases) {
            JsonObject value = element.getAsJsonObject();
            String locale = value.get("locale").getAsString();
            String query = value.get("query").getAsString();
            String expectedId = value.get("expectedCommandId").getAsString();
            String minimumEvidence = value.get("minimumEvidence").getAsString();
            covered.add(locale);
            RetrievalResult result = service(locale, owner("heldout-" + locale),
                    loaded.index(locale), null, 0).retrieveWithConfidence(
                    query, 5, null, RetrievalConfidenceThresholds.defaults());
            RetrievalHit top = result.hits().isEmpty() ? null : result.hits().get(0);
            String failure = null;
            if (top == null || !expectedId.equals(top.toolId())) {
                failure = "wrong top expected=" + expectedId + " actual="
                        + (top == null ? "none" : top.toolId()) + " hits=" + result.hits();
            } else if (!RetrievalEvidenceKind.CURATED_ALIAS.name().equals(minimumEvidence)
                    || (top.rank(1) == Integer.MAX_VALUE
                    && top.evidenceKind() != RetrievalEvidenceKind.CURATED_EXACT)) {
                failure = "missing active-locale alias evidence expected=" + expectedId
                        + " top=" + top;
            } else if (result.confidence().empty() || result.confidence().weak()) {
                failure = "weak confidence expected=" + expectedId + " reason="
                        + result.confidence().reason() + " confidence=" + result.confidence()
                        + " hits=" + result.hits();
            }
            if (failure != null) {
                heldOutFailureCount++;
                if (heldOutFailures.size() < 24) {
                    heldOutFailures.add(locale + " query=" + query + " => " + failure);
                }
            }
        }
        if (heldOutFailureCount != 0) {
            throw new AssertionError("held-out positives failed " + heldOutFailureCount
                    + " case(s): " + heldOutFailures);
        }
        if (!covered.equals(SupportedCommandLocales.nonEnglish())) {
            throw new AssertionError("held-out locale coverage mismatch: " + covered);
        }
    }

    /** A polite mining request may support a shortlist candidate, but never acquires exact authority. */
    public static void arabicPoliteMiningRemainsConservative() {
        String locale = "ar_sa";
        RetrievalResult result = service(locale, owner("arabic-polite-mining"),
                loaded.index(locale), null, 0).retrieveWithConfidence(
                "من فضلك استخرج هذه الكتلة", 5, null, RetrievalConfidenceThresholds.defaults());
        RetrievalHit top = requireTop(result, "mine", "Arabic polite mining candidate");
        if (result.confidence().empty() || result.confidence().weak()
                || !RetrievalConfidence.REASON_STRONG.equals(result.confidence().reason())
                || top.exactAuthority()
                || top.evidenceKind() == RetrievalEvidenceKind.CURATED_EXACT) {
            throw new AssertionError("Arabic polite mining lost supported sparse confidence or gained exact authority");
        }
    }

    public static void pairwiseInactiveLocaleIsolation() {
        JsonArray cases = fixture("retrieval-wrong-locale.json").getAsJsonArray("cases");
        Set<String> pairs = new LinkedHashSet<>();
        ArrayList<String> failures = new ArrayList<>();
        int failureCount = 0;
        for (var element : cases) {
            JsonObject value = element.getAsJsonObject();
            String active = value.get("activeLocale").getAsString();
            String inactive = value.get("inactiveLocale").getAsString();
            String query = value.get("query").getAsString();
            String forbiddenId = value.get("forbiddenCommandId").getAsString();
            if (active.equals(inactive)) throw new AssertionError("wrong-locale fixture contains self pair");
            pairs.add(active + ">" + inactive);
            RetrievalResult result = service(active, owner(active + ">" + inactive),
                    loaded.index(active), null, 0).retrieveWithConfidence(
                    query, 8, null, RetrievalConfidenceThresholds.defaults());
            RetrievalHit forbidden = result.hits().stream()
                    .filter(hit -> forbiddenId.equals(hit.toolId())).findFirst().orElse(null);
            if (forbidden != null) {
                // English remains available on every localized turn. A homograph can therefore
                // produce a canonical sparse candidate without loading the inactive pack.
                int fanout = Math.min(english.documentCount(), 24); // production: topK=8, multiplier=3
                List<RetrievalHit> canonical = english.retrieve(query, fanout);
                int canonicalRank = -1;
                for (int i = 0; i < canonical.size(); i++) {
                    if (forbiddenId.equals(canonical.get(i).toolId())) {
                        canonicalRank = i + 1;
                        break;
                    }
                }
                boolean canonicalOnly = forbidden.evidenceKind() == RetrievalEvidenceKind.CANONICAL_SPARSE
                        && !forbidden.exactAuthority() && canonicalRank > 0
                        && forbidden.rank(0) == canonicalRank
                        && forbidden.rank(1) == Integer.MAX_VALUE
                        && forbidden.rank(2) == Integer.MAX_VALUE
                        && forbidden.rank(3) == Integer.MAX_VALUE;
                if (!canonicalOnly) {
                    failureCount++;
                    if (failures.size() < 16) {
                        failures.add(active + ">" + inactive + " query=" + query
                                + " forbidden=" + forbiddenId + " hit=" + forbidden
                                + " evidence=" + forbidden.evidenceKind()
                                + " canonicalRank=" + canonicalRank);
                    }
                }
            }
        }
        Set<String> expected = new LinkedHashSet<>();
        for (String active : SupportedCommandLocales.nonEnglish()) {
            for (String inactive : SupportedCommandLocales.nonEnglish()) {
                if (!active.equals(inactive)) expected.add(active + ">" + inactive);
            }
        }
        // Supplemental command cases may reuse a pair; every directed pair remains mandatory.
        if (!pairs.equals(expected)) {
            throw new AssertionError("wrong-locale fixture must contain all 30 directed pairs");
        }
        if (failureCount != 0) {
            throw new AssertionError("inactive locale evidence appeared in " + failureCount
                    + " case(s): " + failures);
        }
    }

    private static void productionFixtureIsolationChecks() {
        ArrayList<String> failures = new ArrayList<>();
        try {
            pairwiseInactiveLocaleIsolation();
        } catch (AssertionError failure) {
            failures.add(failure.getMessage());
        }
        try {
            sugarCaneProductionNonIntentsStayWeak();
        } catch (AssertionError failure) {
            failures.add(failure.getMessage());
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("production fixture isolation failed: " + failures);
        }
    }

    public static void sameKeyDifferentLocaleAuthority() {
        String key = "commande locale partagée";
        LocalizedAliasIndex french = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", new SyntheticRow(List.of(key), List.of("intention française unique"), Map.of()))));
        LocalizedAliasIndex german = LocalizedAliasIndex.build(syntheticCatalog("de_de", Map.of(
                "deposit", new SyntheticRow(List.of(key), List.of("eindeutige deutsche Absicht"), Map.of()))));
        ComposedToolRetriever deFirst = service("de_de", owner("same-key-de"), german, null, 0);
        ComposedToolRetriever frSecond = service("fr_fr", owner("same-key-fr"), french, null, 0);
        requireTop(deFirst.retrieveWithConfidence(key, 3, null, RetrievalConfidenceThresholds.defaults()),
                "deposit", "German same-key authority");
        requireTop(frSecond.retrieveWithConfidence(key, 3, null, RetrievalConfidenceThresholds.defaults()),
                "get", "French same-key authority");
        requireTop(frSecond.retrieveWithConfidence(key, 3, null, RetrievalConfidenceThresholds.defaults()),
                "get", "French warm-cache authority");
        requireTop(deFirst.retrieveWithConfidence(key, 3, null, RetrievalConfidenceThresholds.defaults()),
                "deposit", "German warm-cache authority");
    }

    public static void admittedAliasCoverageUsesAnalyzedEvidence() {
        LocalizedAliasIndex french = loaded.index("fr_fr");
        for (String query : List.of("récupère des bûches", "recupere des buches")) {
            LocalizedAliasIndex.PreparedQuery prepared = french.prepareQuery(query);
            if (!french.rankedAliases(prepared, 5).contains("get")) {
                throw new AssertionError("reviewed primary/derived action form lost alias admission");
            }
            assertNear(1.0, french.admittedAliasTokenCoverage(prepared, "get"),
                    "distinctive action support must survive generic filler and an unseen item noun");
            assertNear(0.0, french.admittedAliasTokenCoverage(prepared, "deposit"),
                    "another command's generic vocabulary cannot provide support");
        }
        LocalizedAliasIndex split = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", new SyntheticRow(List.of("zalpha getword"), List.of("zglossonly"),
                        Map.of("item", List.of("zslotonly"))),
                "deposit", new SyntheticRow(List.of("zbeta depositword"), List.of("zothergloss"), Map.of()))));
        LocalizedAliasIndex.PreparedQuery twoActions = split.prepareQuery("zalpha zbeta");
        assertNear(0.5, split.admittedAliasTokenCoverage(twoActions, "get"),
                "candidate coverage counted another command's action token");
        assertNear(0.5, split.admittedAliasTokenCoverage(twoActions, "deposit"),
                "candidate coverage counted another command's action token");
        for (String indirect : List.of("zglossonly", "zslotonly")) {
            assertNear(0.0, split.admittedAliasTokenCoverage(split.prepareQuery(indirect), "get"),
                    "gloss/slot evidence cannot independently become alias confidence");
        }

        SyntheticRow contextRow = new SyntheticRow(List.of("zintent zcontextone zcontexttwo zcontextthree"),
                List.of("zglossaction zcontextone zcontexttwo zcontextthree"),
                Map.of("item", List.of("zcontextone zcontexttwo zcontextthree")));
        LocalizedAliasIndex sharedContext = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", contextRow,
                "deposit", new SyntheticRow(List.of("zotherintent zcontextone zcontexttwo zcontextthree"),
                        List.of("zothergloss zcontextone zcontexttwo zcontextthree"), Map.of()))));
        ComposedToolRetriever sharedService = service("fr_fr", owner("shared-parameter-context"),
                sharedContext, null, 0);
        String contextQuery = "zcontextone zcontexttwo zcontextthree";
        LocalizedAliasIndex.PreparedQuery prepared = sharedContext.prepareQuery(contextQuery);
        if (!sharedContext.rankedAliases(prepared, 5).containsAll(List.of("get", "deposit"))) {
            throw new AssertionError("shared context candidates were removed instead of kept for clarification");
        }
        assertNear(0.0, sharedContext.admittedAliasTokenCoverage(prepared, "get"),
                "shared parameters defeated the competing alias's independent support");
        assertNear(1.0, sharedContext.admittedAliasTokenCoverage(prepared, "deposit"),
                "independent competing alias support was lost");
        RetrievalResult ambiguous = sharedService.retrieveWithConfidence(
                contextQuery, 5, null, RetrievalConfidenceThresholds.defaults());
        RetrievalHit top = requireTop(ambiguous, "get", "shared context shortlist candidate");
        if (!ambiguous.confidence().weak() || top.exactAuthority()
                || ambiguous.hits().stream().noneMatch(hit -> "deposit".equals(hit.toolId()))) {
            throw new AssertionError("parameter-lane bonus promoted context over competing intent support");
        }
        RetrievalResult supported = sharedService.retrieveWithConfidence(
                "zintent zcontextone zcontexttwo zcontextthree zunknown", 5, null,
                RetrievalConfidenceThresholds.defaults());
        RetrievalHit supportedTop = requireTop(supported, "get", "independent alias with parameter context");
        if (supported.confidence().weak() || supportedTop.exactAuthority()) {
            throw new AssertionError("independent sparse alias support was lost or acquired exact authority");
        }
        LocalizedAliasIndex shorthand = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of("get", contextRow)));
        RetrievalResult unopposed = service("fr_fr", owner("reviewed-shorthand"), shorthand, null, 0)
                .retrieveWithConfidence(contextQuery, 5, null, RetrievalConfidenceThresholds.defaults());
        RetrievalHit unopposedTop = requireTop(unopposed, "get", "reviewed shorthand without competing intent");
        if (unopposed.confidence().weak() || unopposedTop.exactAuthority()) {
            throw new AssertionError("shared slot vocabulary alone rejected a supported reviewed shorthand");
        }
    }

    public static void normativeFusionVectors() {
        LocalizedAliasIndex exactIndex = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", new SyntheticRow(List.of("récupère les bûches"),
                        List.of("collecter une ressource précise"), Map.of()))));
        ComposedToolRetriever exactService = service("fr_fr", owner("fusion-exact"), exactIndex, null, 0);
        RetrievalHit canonicalExact = requireTop(exactService.retrieveWithConfidence(
                "get", 3, null, RetrievalConfidenceThresholds.defaults()), "get", "canonical exact");
        if (!canonicalExact.exactAuthority() || canonicalExact.score() != 1.0
                || canonicalExact.evidenceKind() != RetrievalEvidenceKind.CANONICAL_EXACT) {
            throw new AssertionError("canonical exact vector failed");
        }
        RetrievalHit curatedExact = requireTop(exactService.retrieveWithConfidence(
                "récupère les bûches", 3, null, RetrievalConfidenceThresholds.defaults()),
                "get", "curated exact");
        if (!curatedExact.exactAuthority() || curatedExact.score() != 0.95
                || curatedExact.evidenceKind() != RetrievalEvidenceKind.CURATED_EXACT) {
            throw new AssertionError("curated exact vector failed");
        }

        LocalizedAliasIndex weightedIndex = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", new SyntheticRow(List.of("zalpha auxiliaire"),
                        List.of("zbeta explication"), Map.of("item", List.of("zgamma argument"))))));
        RetrievalResult weighted = service("fr_fr", owner("fusion-weighted"), weightedIndex, null, 0)
                .retrieveWithConfidence("zalpha zbeta zgamma", 3, null,
                        RetrievalConfidenceThresholds.defaults());
        RetrievalHit weightedHit = requireTop(weighted, "get", "weighted RRF");
        if (weightedHit.rank(0) != Integer.MAX_VALUE || weightedHit.rank(1) != 1
                || weightedHit.rank(2) != 1 || weightedHit.rank(3) != 1) {
            throw new AssertionError("weighted RRF ranks changed: "
                    + Arrays.toString(weightedHit.retrieverRanks()));
        }
        double expectedWeighted = (1.0 + ComposedToolRetriever.GLOSS_WEIGHT
                + ComposedToolRetriever.SLOT_WEIGHT) / (ComposedToolRetriever.RRF_K + 1.0);
        assertNear(expectedWeighted, weightedHit.score(), "weighted RRF score");

        LocalizedAliasIndex glossOnly = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", new SyntheticRow(List.of("zzaliasunused"),
                        List.of("zglossonly explication"), Map.of()))));
        ComposedToolRetriever glossService = service("fr_fr", owner("fusion-weak"), glossOnly, null, 0);
        RetrievalResult defaultWeak = glossService.retrieveWithConfidence(
                "zglossonly", 3, null, RetrievalConfidenceThresholds.defaults());
        requireTop(defaultWeak, "get", "gloss-only weak vector");
        if (!defaultWeak.confidence().weak()
                || !RetrievalConfidence.REASON_INDIRECT_ONLY.equals(defaultWeak.confidence().reason())) {
            throw new AssertionError("gloss-only evidence lost its conservative source boundary");
        }
        RetrievalResult permissive = glossService.retrieveWithConfidence(
                "zglossonly", 3, null, new RetrievalConfidenceThresholds(0, 0, 0, true));
        if (!permissive.confidence().weak()
                || !RetrievalConfidence.REASON_INDIRECT_ONLY.equals(permissive.confidence().reason())) {
            throw new AssertionError("retired rank thresholds promoted indirect evidence");
        }

        assertDeterministicFusionTie();
    }

    public static void genericTokenOwnerCutoffIsDeterministic() {
        LocalizedAliasIndex index = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", new SyntheticRow(List.of("zsix zfive zget"), List.of("zglossget"), Map.of()),
                "smelt", new SyntheticRow(List.of("zsix zfive zsmelt"), List.of("zglosssmelt"), Map.of()),
                "smith", new SyntheticRow(List.of("zsix zfive zsmith"), List.of("zglosssmith"), Map.of()),
                "goto", new SyntheticRow(List.of("zsix zfive zgoto"), List.of("zglossgoto"), Map.of()),
                "deposit", new SyntheticRow(List.of("zsix zfive zdeposit"), List.of("zglossdeposit"), Map.of()),
                "attack", new SyntheticRow(List.of("zsix zattack"), List.of("zglossattack"), Map.of()))));

        List<String> sixOwnerWithDistinctive = index.rankedAliases("zsix zget request", 10);
        if (!sixOwnerWithDistinctive.equals(List.of("get"))) {
            throw new AssertionError("generic six-owner token affected distinctive ranking: "
                    + sixOwnerWithDistinctive);
        }
        List<String> fiveOwner = index.rankedAliases("zfive", 10);
        if (fiveOwner.size() != 5 || fiveOwner.contains("attack")) {
            throw new AssertionError("five-owner boundary token was not retained: " + fiveOwner);
        }
        if (index.rankedAliases("zsix", 10).size() != 6) {
            throw new AssertionError("generic-only query did not preserve deterministic legacy ranking");
        }
    }

    public static void localizedEnglishSparseFallbackIsPreserved() {
        String query = "refresh a remembered chest record";
        List<RetrievalHit> expected = english.retrieve(query, 5);
        if (expected.isEmpty()) throw new AssertionError("canonical fallback fixture produced no baseline hit");
        LocalizedAliasIndex index = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", new SyntheticRow(List.of("zlocalonly zalias"),
                        List.of("zlocalonly zgloss"), Map.of()))));
        RetrievalResult actual = service("fr_fr", owner("localized-english-fallback"), index, null, 0)
                .retrieveWithConfidence(query, 5, null, RetrievalConfidenceThresholds.defaults());
        RetrievalHit top = requireTop(actual, expected.get(0).toolId(), "localized English sparse fallback");
        if (top.evidenceKind() != RetrievalEvidenceKind.CANONICAL_SPARSE) {
            throw new AssertionError("localized English fallback lost canonical sparse authority");
        }
    }

    private static void assertDeterministicFusionTie() {
        String query = "storage item";
        List<RetrievalHit> baseline = english.retrieve(query, 5);
        if (baseline.size() < 2) throw new AssertionError("canonical tie fixture needs two baseline hits");
        String canonicalFirst = baseline.get(0).toolId();
        String canonicalSecond = baseline.get(1).toolId();
        Map<String, SyntheticRow> rows = new LinkedHashMap<>();
        rows.put(canonicalFirst, new SyntheticRow(
                List.of("storage zztieone"), List.of("zzglossone"), Map.of()));
        rows.put(canonicalSecond, new SyntheticRow(
                List.of("storage item zztiethree"), List.of("zzglosstwo"), Map.of()));
        LocalizedAliasIndex index = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", rows));
        RetrievalResult tied = service("fr_fr", owner("fusion-tie"), index, null, 0)
                .retrieveWithConfidence(query, 5, null, RetrievalConfidenceThresholds.defaults());
        RetrievalHit first = findHit(tied, canonicalFirst);
        RetrievalHit second = findHit(tied, canonicalSecond);
        if (first.rank(0) != 1 || first.rank(1) != 2
                || second.rank(0) != 2 || second.rank(1) != 1) {
            throw new AssertionError("opposing fusion ranks changed");
        }
        assertNear(first.score(), second.score(), "fusion tie score");
        List<String> tiedIds = tied.hits().stream()
                .filter(hit -> Math.abs(hit.score() - first.score()) <= 1.0e-15)
                .map(RetrievalHit::toolId).toList();
        List<String> sorted = tiedIds.stream().sorted().toList();
        if (!tiedIds.equals(sorted)
                || tied.confidence().weak()
                || !RetrievalConfidence.REASON_STRONG.equals(tied.confidence().reason())
                || tied.hits().stream().anyMatch(RetrievalHit::exactAuthority)) {
            throw new AssertionError("supported fusion tie lost alternatives or gained exact authority");
        }
    }

    public static void slotOnlyCannotEmitCandidate() {
        LocalizedAliasIndex synthetic = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "deposit", new SyntheticRow(List.of("zintent dépôt"),
                        List.of("zranger les objets"), Map.of("container", List.of("zcontaineronly"))))));
        if (!synthetic.rankedSlots("zcontaineronly", Set.of(), 5).isEmpty()) {
            throw new AssertionError("slot lane admitted an intent without an existing candidate");
        }
        RetrievalResult isolated = service("fr_fr", owner("slot-only"), synthetic, null, 0)
                .retrieveWithConfidence("zcontaineronly", 5, null,
                        RetrievalConfidenceThresholds.defaults());
        if (!isolated.hits().isEmpty()) {
            throw new AssertionError("slot-only synthetic query emitted a candidate");
        }

        JsonArray cases = fixture("retrieval-ambiguity.json").getAsJsonArray("cases");
        for (var element : cases) {
            JsonObject value = element.getAsJsonObject();
            if (value.get("expectedCandidate").getAsBoolean()) continue;
            String locale = value.get("locale").getAsString();
            if (!SupportedCommandLocales.isNonEnglish(locale)) continue;
            String commandId = value.get("commandId").getAsString();
            String slotId = value.get("slotId").getAsString();
            LocalizedAliasIndex fixtureIndex = LocalizedAliasIndex.build(syntheticCatalog(locale, Map.of(
                    commandId, new SyntheticRow(
                            List.of(value.get("alias").getAsString()),
                            List.of(value.get("gloss").getAsString()),
                            Map.of(slotId, List.of(value.get("slotTerm").getAsString()))))));
            RetrievalResult result = service(locale, owner("slot-" + locale),
                    fixtureIndex, null, 0).retrieveWithConfidence(
                    value.get("query").getAsString(), 5, null,
                    RetrievalConfidenceThresholds.defaults());
            if (!result.hits().isEmpty()
                    || !value.get("expectedReason").getAsString().equals(result.confidence().reason())) {
                throw new AssertionError("parameter-only fixture emitted a candidate for " + locale);
            }
        }
    }

    public static void productionAmbiguityCannotPromoteForbiddenIntent() {
        JsonArray cases = fixture("retrieval-ambiguity.json").getAsJsonArray("cases");
        List<String> failures = new ArrayList<>();
        int caseNumber = 0;
        for (var element : cases) {
            caseNumber++;
            JsonObject value = element.getAsJsonObject();
            if (value.get("expectedCandidate").getAsBoolean()) continue;
            String locale = value.get("locale").getAsString();
            if (!SupportedCommandLocales.isNonEnglish(locale)) continue;
            String forbiddenId = value.get("commandId").getAsString();
            RetrievalResult result = service(locale, owner("production-ambiguity-" + caseNumber),
                    loaded.index(locale), null, 0).retrieveWithConfidence(
                    value.get("query").getAsString(), 5, null,
                    RetrievalConfidenceThresholds.defaults());
            RetrievalHit top = result.hits().isEmpty() ? null : result.hits().get(0);
            if (top != null && forbiddenId.equals(top.toolId()) && !result.confidence().weak()) {
                failures.add("case=" + caseNumber + " locale=" + locale + " forbidden=" + forbiddenId
                        + " query=" + value.get("query").getAsString()
                        + " evidence=" + top.evidenceKind() + " exact=" + top.exactAuthority()
                        + " confidence=" + result.confidence());
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("production ambiguity promoted forbidden intent in " + failures.size()
                    + " cases: " + String.join(" | ", failures.stream().limit(8).toList()));
        }
    }

    public static void sugarCaneProductionNonIntentsStayWeak() {
        JsonObject fixture = fixture("sugarcane-retrieval.json");
        if (!fixture.has("schemaVersion") || fixture.get("schemaVersion").getAsInt() != 2) {
            throw new AssertionError("sugar cane retrieval fixture schema mismatch");
        }
        JsonArray cases = fixture.getAsJsonArray("cases");
        if (cases == null || cases.size() == 0) {
            throw new AssertionError("sugar cane retrieval fixture has no cases");
        }
        int caseNumber = 0;
        ArrayList<String> failures = new ArrayList<>();
        int failureCount = 0;
        for (var element : cases) {
            caseNumber++;
            JsonObject value = element.getAsJsonObject();
            String locale = value.get("locale").getAsString();
            String query = value.get("query").getAsString();
            JsonArray forbidden = value.getAsJsonArray("forbiddenCommandIds");
            if (!SupportedCommandLocales.isNonEnglish(locale) || query.isBlank()
                    || forbidden == null || forbidden.size() == 0) {
                throw new AssertionError("invalid sugar cane retrieval case " + caseNumber);
            }
            RetrievalResult result = service(locale, owner("sugar-cane-" + caseNumber),
                    loaded.index(locale), null, 0).retrieveWithConfidence(
                    query, 5, null, RetrievalConfidenceThresholds.defaults());
            RetrievalHit top = result.hits().isEmpty() ? null : result.hits().get(0);
            if (top == null || result.confidence().weak()) continue;
            for (var forbiddenElement : forbidden) {
                String forbiddenId = forbiddenElement.getAsString();
                if (forbiddenId.equals(top.toolId())) {
                    failureCount++;
                    if (failures.size() < 16) {
                        failures.add("case=" + caseNumber + " locale=" + locale
                                + " command=" + forbiddenId + " query=" + query
                                + " evidence=" + top.evidenceKind()
                                + " confidence=" + result.confidence());
                    }
                }
            }
        }
        if (failureCount != 0) {
            throw new AssertionError("sugar cane non-intent promoted forbidden command in "
                    + failureCount + " case(s): " + failures);
        }
    }

    public static void parameterOnlyReviewedSlotEvidence() {
        LocalizedAliasIndex onePhrase = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", new SyntheticRow(List.of("zfetch zcane zone ztwo"), List.of("zfetch detail"),
                        Map.of("item", List.of("zcane zone ztwo"))))));
        String bareItemQuery = "zcane zone ztwo";
        LocalizedAliasIndex.PreparedQuery bareItem = onePhrase.prepareQuery(bareItemQuery);
        if (onePhrase.parameterOnlyEvidence(bareItem, "get")
                || onePhrase.parameterOnlyEvidence(onePhrase.prepareQuery("zunknown"), "get")
                || onePhrase.parameterOnlyEvidence(onePhrase.prepareQuery("zfetch zcane zone ztwo"), "get")) {
            throw new AssertionError("a single slot owner or unknown tokens cannot prove cross-row ambiguity");
        }
        RetrievalResult bare = service("fr_fr", owner("one-slot-parameter"), onePhrase, null, 0)
                .retrieveWithConfidence(bareItemQuery, 5, null, RetrievalConfidenceThresholds.defaults());
        requireTop(bare, "get", "one-slot parameter shortlist");
        if (bare.confidence().weak()) {
            throw new AssertionError("unopposed reviewed shorthand lost confidence");
        }

        SyntheticRow candidate = new SyntheticRow(List.of("zfetch zshared zmaterial"),
                List.of("zdetail"), Map.of("item", List.of(
                        "zshared zmaterial zslotone", "zdetail zslotthree")));
        SyntheticRow competitor = new SyntheticRow(List.of("zotherintent"),
                List.of("zothergloss"), Map.of("container", List.of("zshared zmaterial zslottwo")));
        LocalizedAliasIndex twoRows = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", candidate, "deposit", competitor)));
        String query = "zshared zmaterial zdetail";
        LocalizedAliasIndex.PreparedQuery prepared = twoRows.prepareQuery(query);
        if (twoRows.parameterOnlyEvidence(prepared, "get")
                || twoRows.parameterOnlyEvidence(prepared, "deposit")) {
            throw new AssertionError("a union of slot phrases cannot replace one complete K phrase");
        }
        RetrievalResult crossRow = service("fr_fr", owner("cross-row-parameter"), twoRows, null, 0)
                .retrieveWithConfidence(query, 5, null, RetrievalConfidenceThresholds.defaults());
        requireTop(crossRow, "get", "cross-row parameter shortlist");
        if (crossRow.confidence().weak()) {
            throw new AssertionError("split slot phrases suppressed reviewed shorthand");
        }

        SyntheticRow completeCandidate = new SyntheticRow(List.of("zfetch zshared zmaterial"),
                List.of("zdetail"), Map.of("item", List.of("zshared zmaterial zdetail zslotone")));
        LocalizedAliasIndex completeRows = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", completeCandidate, "deposit", competitor)));
        LocalizedAliasIndex.PreparedQuery completeQuery = completeRows.prepareQuery(query);
        if (!completeRows.parameterOnlyEvidence(completeQuery, "get")
                || completeRows.parameterOnlyEvidence(completeQuery, "deposit")) {
            throw new AssertionError("both reviewed slot conditions must hold for candidate raw alias support");
        }
        RetrievalResult complete = service("fr_fr", owner("complete-cross-row-parameter"), completeRows, null, 0)
                .retrieveWithConfidence(query, 5, null, RetrievalConfidenceThresholds.defaults());
        requireTop(complete, "get", "complete cross-row parameter shortlist");
        if (!complete.confidence().weak()
                || !RetrievalConfidence.REASON_PARAMETER_ONLY.equals(complete.confidence().reason())) {
            throw new AssertionError("complete reviewed parameter evidence gained executable confidence");
        }
        SyntheticRow sameOwnerCandidate = new SyntheticRow(List.of("zfetch zshared zmaterial"),
                List.of("zdetail"), Map.of("item", List.of(
                        "zshared zmaterial zdetail zslotone", "zshared zmaterial zslotalternate")));
        LocalizedAliasIndex sameOwner = LocalizedAliasIndex.build(syntheticCatalog("fr_fr", Map.of(
                "get", sameOwnerCandidate)));
        if (sameOwner.parameterOnlyEvidence(sameOwner.prepareQuery(query), "get")) {
            throw new AssertionError("two matching slot phrases from one command counted as two rows");
        }
        RetrievalResult sameOwnerResult = service("fr_fr", owner("same-owner-slots"), sameOwner, null, 0)
                .retrieveWithConfidence(query, 5, null, RetrievalConfidenceThresholds.defaults());
        requireTop(sameOwnerResult, "get", "same-owner reviewed shorthand");
        if (sameOwnerResult.confidence().weak()) {
            throw new AssertionError("same-owner slot phrases suppressed reviewed shorthand");
        }

        LocalizedAliasIndex chinese = loaded.index("zh_cn");
        String actionQuery = "种植甘蔗";
        if (chinese.parameterOnlyEvidence(chinese.prepareQuery(actionQuery), "plant_farm")) {
            throw new AssertionError("Chinese planting action was mistaken for parameter-only cane");
        }
        RetrievalResult action = service("zh_cn", owner("production-chinese-cane-action"), chinese, null, 0)
                .retrieveWithConfidence(actionQuery, 5, null, RetrievalConfidenceThresholds.defaults());
        requireTop(action, "plant_farm", "Chinese cane action");
        if (RetrievalConfidence.REASON_PARAMETER_ONLY.equals(action.confidence().reason())) {
            throw new AssertionError("Chinese planting action was downgraded as parameter-only: top="
                    + action.hits().get(0) + " confidence=" + action.confidence());
        }
        String supportedActionQuery = "给已登记的甘蔗沟最多补种五株";
        if (chinese.parameterOnlyEvidence(chinese.prepareQuery(supportedActionQuery), "plant_farm")) {
            throw new AssertionError("reviewed Chinese plant request was mistaken for parameter-only cane");
        }
        RetrievalResult supportedAction = service("zh_cn", owner("supported-chinese-cane-action"), chinese, null, 0)
                .retrieveWithConfidence(supportedActionQuery, 5, null, RetrievalConfidenceThresholds.defaults());
        requireTop(supportedAction, "plant_farm", "reviewed Chinese cane action");
        if (supportedAction.confidence().weak()) {
            throw new AssertionError("reviewed Chinese planting action lost executable confidence: top="
                    + supportedAction.hits().get(0) + " confidence=" + supportedAction.confidence());
        }

        String frenchParameter = "le centre de la parcelle ordinaire ou la source A de la tranchée de canne à sucre";
        LocalizedAliasIndex french = loaded.index("fr_fr");
        if (!french.parameterOnlyEvidence(french.prepareQuery(frenchParameter), "setup_farm")) {
            throw new AssertionError("reviewed French source-A slot failed canonical parameter gate");
        }
        RetrievalResult canonical = service("fr_fr", owner("canonical-parameter"), french, null, 0)
                .retrieveWithConfidence(frenchParameter, 5, null, RetrievalConfidenceThresholds.defaults());
        RetrievalHit canonicalTop = requireTop(canonical, "setup_farm", "canonical parameter shortlist");
        if (canonicalTop.evidenceKind() != RetrievalEvidenceKind.CANONICAL_SPARSE
                || canonicalTop.rank(0) == Integer.MAX_VALUE || !canonical.confidence().weak()
                || !RetrievalConfidence.REASON_PARAMETER_ONLY.equals(canonical.confidence().reason())) {
            throw new AssertionError("canonical English overlap bypassed reviewed parameter evidence");
        }
    }
    public static void learnedCannotDisplaceExact() {
        String locale = "fr_fr";
        UUID owner = owner("learned-ceiling");
        LocalizedAliasIndex index = loaded.index(locale);
        String exactId = "get";
        String conflictingId = "deposit";
        String exactPhrase = index.commands().get(exactId).aliases().get(0).text();
        LearnedAliasIndex collision = LearnedAliasIndex.create(owner, locale, 7, List.of(
                new LearnedAliasIndex.Entry(owner, locale, conflictingId, List.of(exactPhrase))));
        RetrievalResult baseline = service(locale, owner, index, null, 7)
                .retrieveWithConfidence(exactPhrase, 5, null, RetrievalConfidenceThresholds.defaults());
        RetrievalResult withLearned = service(locale, owner, index, collision, 7)
                .retrieveWithConfidence(exactPhrase, 5, null, RetrievalConfidenceThresholds.defaults());
        RetrievalHit expected = requireTop(baseline, exactId, "curated baseline");
        RetrievalHit actual = requireTop(withLearned, exactId, "learned collision");
        if (!actual.exactAuthority() || actual.evidenceKind() != RetrievalEvidenceKind.CURATED_EXACT
                || expected.score() != actual.score()) {
            throw new AssertionError("learned alias displaced exact authority");
        }

        String learnedPhrase = "zqxv learned owner phrase";
        LearnedAliasIndex learnedOnly = LearnedAliasIndex.create(owner, locale, 8, List.of(
                new LearnedAliasIndex.Entry(owner, locale, conflictingId, List.of(learnedPhrase))));
        RetrievalResult weak = service(locale, owner, index, learnedOnly, 8)
                .retrieveWithConfidence(learnedPhrase, 5, null, RetrievalConfidenceThresholds.defaults());
        RetrievalHit learnedHit = requireTop(weak, conflictingId, "learned-only vector");
        if (learnedHit.exactAuthority() || learnedHit.evidenceKind() != RetrievalEvidenceKind.LEARNED
                || !weak.confidence().weak()
                || !RetrievalConfidence.REASON_LEARNED_ONLY.equals(weak.confidence().reason())) {
            throw new AssertionError("learned-only confidence ceiling changed");
        }
    }

    public static void missingCuratedIndexFallsBackBeforePublication() {
        RetrievalTurnSnapshot provisional = RetrievalTurnSnapshot.available(
                owner("missing-pack"), "fr_fr", "fr_fr", TEST_HASH,
                CanonicalCommandContracts.canonicalCommandSetHash(), 4, false);
        ComposedToolRetriever composed = new ComposedToolRetriever(english, null, null, provisional);
        RetrievalTurnSnapshot effective = composed.effectiveSnapshot();
        if (effective == null || !effective.isEnglishFallback() || effective.learningAllowed()
                || !RetrievalFailureReason.PACK_UNAVAILABLE.code().equals(effective.packStatusReason())) {
            throw new AssertionError("missing curated index did not freeze English fallback");
        }
        RetrievalResult result = composed.retrieveWithConfidence(
                "get logs", 3, null, RetrievalConfidenceThresholds.defaults(), effective);
        if (result.hits().isEmpty()) throw new AssertionError("English fallback returned no canonical hits");
    }

    public static void sealedMissingCuratedIndexCannotMixEnglishHits() {
        RetrievalTurnSnapshot published = RetrievalTurnSnapshot.available(
                owner("sealed-missing-pack"), "fr_fr", "fr_fr", TEST_HASH,
                CanonicalCommandContracts.canonicalCommandSetHash(), 4, false);
        RetrievalTurnCoordinator turn = RetrievalTurnCoordinator.sealed(published);
        ComposedToolRetriever composed = new ComposedToolRetriever(
                english, null, null, published, turn);
        RetrievalResult result = composed.retrieveWithConfidence(
                "get logs", 3, null, RetrievalConfidenceThresholds.defaults(), published);
        if (!published.equals(turn.snapshot()) || !result.hits().isEmpty()
                || !RetrievalFailureReason.PACK_UNAVAILABLE.code().equals(
                        result.confidence().reason())) {
            throw new AssertionError("sealed localized turn mixed canonical English fallback hits");
        }
    }

    public static void boundedPerformanceAndNPlusOneEviction() {
        JsonObject performance = fixture("retrieval-performance.json");
        int queryCount = performance.get("queryCount").getAsInt();
        int maxCurated = performance.get("maxCuratedIndexes").getAsInt();
        int maxLearned = performance.get("maxLearnedIndexes").getAsInt();
        long heapCeiling = performance.get("maxEstimatedHeapBytes").getAsLong();
        long p95Ceiling = performance.get("maxP95Milliseconds").getAsLong() * 1_000_000L;
        long p99Ceiling = performance.get("maxP99Milliseconds").getAsLong() * 1_000_000L;

        List<ComposedToolRetriever> services = new ArrayList<>();
        List<String> queries = new ArrayList<>();
        long curatedBytes = 0;
        for (String locale : SupportedCommandLocales.nonEnglish()) {
            LocalizedAliasIndex index = loaded.index(locale);
            curatedBytes = Math.addExact(curatedBytes, index.estimatedBytes());
            services.add(service(locale, owner("performance-" + locale), index, null, 0));
            queries.add(index.commands().values().iterator().next().aliases().get(0).text());
        }
        if (services.size() != maxCurated
                || ProductionLocaleCatalogLoader.cachedIndexCount() > maxCurated) {
            throw new AssertionError("curated index cache bound changed");
        }
        for (int i = 0; i < 1000; i++) {
            int lane = i % services.size();
            services.get(lane).retrieve(queries.get(lane), 5);
        }
        long[] elapsed = new long[queryCount];
        for (int i = 0; i < queryCount; i++) {
            int lane = i % services.size();
            long started = System.nanoTime();
            services.get(lane).retrieve(queries.get(lane), 5);
            elapsed[i] = System.nanoTime() - started;
        }
        Arrays.sort(elapsed);
        long p95 = percentile(elapsed, 0.95);
        long p99 = percentile(elapsed, 0.99);
        if (p95 > p95Ceiling || p99 > p99Ceiling) {
            throw new AssertionError("localized query budget exceeded: p95=" + p95
                    + "ns p99=" + p99 + "ns");
        }

        LearnedAliasIndexCache learnedCache = new LearnedAliasIndexCache();
        for (int i = 0; i < maxLearned + 1; i++) {
            UUID owner = owner("learned-performance-" + i);
            long revision = i;
            learnedCache.getOrBuild(owner, "fr_fr", revision,
                    () -> LearnedAliasIndex.empty(owner, "fr_fr", revision));
        }
        if (learnedCache.size() != maxLearned
                || learnedCache.size() > LearnedAliasIndexCache.MAX_ENTRIES) {
            throw new AssertionError("N+1 learned LRU eviction failed");
        }
        long totalEstimate = Math.addExact(curatedBytes, learnedCache.estimatedBytes());
        if (totalEstimate > heapCeiling) {
            throw new AssertionError("localized retrieval heap estimate exceeded: " + totalEstimate);
        }
    }

    private static ProductionLocaleCatalogLoader.LoadResult requireAllProductionPacks() {
        ProductionLocaleCatalogLoader.LoadResult result = ProductionLocaleCatalogLoader.load(
                LocalizedToolRetrieverSelfTest.class.getClassLoader());
        if (result.indexes().size() != SupportedCommandLocales.nonEnglish().size()) {
            throw new AssertionError("not all production locale packs are available: " + result.statuses());
        }
        for (String locale : SupportedCommandLocales.nonEnglish()) {
            ProductionLocaleCatalogLoader.Status status = result.status(locale);
            if (status == null || !status.available()) {
                throw new AssertionError("production locale unavailable: " + locale);
            }
        }
        return result;
    }

    private static ComposedToolRetriever service(String locale, UUID owner,
                                                  LocalizedAliasIndex index,
                                                  LearnedAliasIndex learned, long revision) {
        String packHash = loaded == null || loaded.status(locale) == null
                ? TEST_HASH : loaded.status(locale).packSha256();
        RetrievalTurnSnapshot snapshot = RetrievalTurnSnapshot.available(
                owner, locale, locale, packHash,
                CanonicalCommandContracts.canonicalCommandSetHash(), revision, false);
        return new ComposedToolRetriever(english, index, learned, snapshot);
    }

    private static List<String> phraseQueries(CommandLocaleNormalizationProfiles.Profile profile,
                                              RetrievalLocaleCatalog.V2Phrase phrase) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        values.add(phrase.text());
        values.addAll(profile.derivedForms(phrase.text(), Set.copyOf(phrase.matchForms())));
        return List.copyOf(values);
    }

    private static CommandLocaleNormalizationProfiles.Profile profile(String locale) {
        return CommandLocaleNormalizationProfiles.all().values().stream()
                .filter(value -> locale.equals(value.locale()))
                .findFirst().orElseThrow(() -> new AssertionError("profile missing: " + locale));
    }

    private static RetrievalHit requireTop(RetrievalResult result, String expectedId, String label) {
        if (result.hits().isEmpty() || !expectedId.equals(result.hits().get(0).toolId())) {
            throw new AssertionError(label + " expected " + expectedId + " but got " + result.hits());
        }
        return result.hits().get(0);
    }

    private static RetrievalHit findHit(RetrievalResult result, String id) {
        return result.hits().stream().filter(hit -> id.equals(hit.toolId())).findFirst()
                .orElseThrow(() -> new AssertionError("missing fused hit: " + id));
    }

    private static void assertSameResult(RetrievalResult expected, RetrievalResult actual, String label) {
        if (!expected.confidence().equals(actual.confidence())
                || expected.hits().size() != actual.hits().size()) {
            throw new AssertionError(label);
        }
        for (int i = 0; i < expected.hits().size(); i++) {
            RetrievalHit left = expected.hits().get(i);
            RetrievalHit right = actual.hits().get(i);
            if (!left.toolId().equals(right.toolId()) || left.score() != right.score()
                    || !Arrays.equals(left.retrieverRanks(), right.retrieverRanks())) {
                throw new AssertionError(label);
            }
        }
    }

    private static void assertNear(double expected, double actual, String label) {
        if (Math.abs(expected - actual) > 1.0e-12) {
            throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
        }
    }

    private static long percentile(long[] sorted, double percentile) {
        int index = Math.max(0, (int) Math.ceil(sorted.length * percentile) - 1);
        return sorted[Math.min(index, sorted.length - 1)];
    }

    private static JsonObject fixture(String name) {
        String path = FIXTURE_ROOT + name;
        try (InputStream input = LocalizedToolRetrieverSelfTest.class.getClassLoader()
                .getResourceAsStream(path)) {
            if (input == null) throw new AssertionError("fixture missing: " + path);
            return JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8))
                    .getAsJsonObject();
        } catch (AssertionError failure) {
            throw failure;
        } catch (Exception failure) {
            throw new AssertionError("fixture unreadable: " + path, failure);
        }
    }

    private static RetrievalLocaleCatalog.V2Catalog syntheticCatalog(
            String locale, Map<String, SyntheticRow> definitions) {
        LinkedHashMap<String, RetrievalLocaleCatalog.V2CommandRow> rows = new LinkedHashMap<>();
        definitions.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            String id = entry.getKey();
            SyntheticRow value = entry.getValue();
            CanonicalCommandContracts.Intent intent = CanonicalCommandContracts.require(id);
            List<RetrievalLocaleCatalog.V2Phrase> aliases = value.aliases().stream()
                    .map(LocalizedToolRetrieverSelfTest::primaryPhrase).toList();
            List<RetrievalLocaleCatalog.V2Phrase> glosses = value.glosses().stream()
                    .map(LocalizedToolRetrieverSelfTest::primaryPhrase).toList();
            List<RetrievalLocaleCatalog.V2Slot> slots = value.slots().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .filter(slot -> intent.canonicalSlots().contains(slot.getKey()))
                    .map(slot -> new RetrievalLocaleCatalog.V2Slot(slot.getKey(),
                            slot.getValue().stream().map(LocalizedToolRetrieverSelfTest::primaryPhrase).toList(),
                            null))
                    .toList();
            RetrievalLocaleCatalog.V2Provenance provenance =
                    new RetrievalLocaleCatalog.V2Provenance(
                            locale + "/" + id + "-author.json",
                            locale + "/" + id + "-fluent.json",
                            locale + "/opaque-" + id + "-blind.json",
                            locale + "/" + id + "-adjudication.json");
            rows.put(id, new RetrievalLocaleCatalog.V2CommandRow(
                    id, intent.sourceIntentRevision(), intent.canonicalContractHash(),
                    aliases, glosses, slots, 1, provenance));
        });
        return new RetrievalLocaleCatalog.V2Catalog(2, locale, "test-1", rows, TEST_HASH);
    }

    private static RetrievalLocaleCatalog.V2Phrase primaryPhrase(String text) {
        return new RetrievalLocaleCatalog.V2Phrase(text, List.of("PRIMARY"), null);
    }

    private static UUID owner(String seed) {
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8));
    }

    private record SyntheticRow(List<String> aliases, List<String> glosses,
                                Map<String, List<String>> slots) {
        private SyntheticRow {
            aliases = List.copyOf(aliases);
            glosses = List.copyOf(glosses);
            LinkedHashMap<String, List<String>> copy = new LinkedHashMap<>();
            slots.forEach((key, value) -> copy.put(key, List.copyOf(value)));
            slots = Map.copyOf(copy);
        }
    }
}
