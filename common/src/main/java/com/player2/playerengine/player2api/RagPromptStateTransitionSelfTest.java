package com.player2.playerengine.player2api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.player2.playerengine.PlayerEngineController;
import com.player2.playerengine.commands.base.ArgParser;
import com.player2.playerengine.commands.base.Command;
import com.player2.playerengine.commands.base.CommandExecutor;
import com.player2.playerengine.player2api.config.Player2ServerConfigHolder;
import com.player2.playerengine.retrieval.*;
import com.player2.playerengine.retrieval.learning.LearnedAliasIndex;
import com.player2.playerengine.retrieval.locale.LocalizedAliasIndex;
import com.player2.playerengine.retrieval.locale.ProductionLocaleCatalogLoader;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Offline production retrieval -> prompt transition -> renderer checks, run by farmingSelfTest. */
public final class RagPromptStateTransitionSelfTest {
    private RagPromptStateTransitionSelfTest() {}

    public static void main(String[] args) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        runAll();
    }

    public static void runAll() {
        var config = Player2ServerConfigHolder.get();
        boolean priorDeep = config.isEnableDeepCheckRephrase();
        String priorCompact = System.getProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY);
        try {
            config.setEnableDeepCheckRephrase(false);
            System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, "true");
            ToolMetadataRegistry registry = ToolMetadataRegistry.create(SeedToolMetadata.retrievable());
            ToolRetriever canonical = ToolRetriever.buildInMemory(registry);
            CommandExecutor executor = liveCommands();
            sevenQueryReplay(canonical, executor);
            emptyAndCachePaths(canonical, executor);
            ambiguousAndMultipleIntent(canonical, executor);
            budgetAndMissingCommands(registry, liveCommands());
            localeAndLearnedBoundaries(canonical, executor);
            frenchWoodcuttingRegression(canonical, executor);
            preservedStrongSurveyControls(canonical, executor);
            finalRequestEnvelope(canonical, executor);
            RetrievalTraceLoggerSelfTest.runAll();
            require(RagPromptBuilder.hasSubstantiveGoalText("собери древесину пожалуйста", 10)
                            && RagPromptBuilder.hasSubstantiveGoalText("اجمع الخشب وضعه في المخزن", 10)
                            && RagPromptBuilder.hasSubstantiveGoalText("请收集木头然后放进储物箱", 10)
                            && !RagPromptBuilder.hasSubstantiveGoalText("! ?  ", 1)
                            && !RagPromptBuilder.hasSubstantiveGoalText("木", 2),
                    "goal admission must count Unicode letters/digits without changing the minimum");
        } finally {
            config.setEnableDeepCheckRephrase(priorDeep);
            if (priorCompact == null) System.clearProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY);
            else System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, priorCompact);
        }
    }

    private static void preservedStrongSurveyControls(ToolRetriever canonical, CommandExecutor executor) {
        var catalog = ProductionLocaleCatalogLoader.load(RagPromptStateTransitionSelfTest.class.getClassLoader());
        List<String> failures = new ArrayList<>();
        // All 18 correctly strong survey rows from the frozen baseline; do not weaken their expectations.
        for (String[] control : new String[][] {
                {"fr_fr", "mange un peu", "eat_food"},
                {"fr_fr", "range les ressources dans un coffre proche", "deposit"},
                {"fr_fr", "Ellie, mets cette armure avant de sortir", "equip"},
                {"es_es", "come un poco", "eat_food"},
                {"es_es", "guarda los recursos en un cofre cercano", "deposit"},
                {"de_de", "iss ein bisschen", "eat_food"},
                {"de_de", "räume die Ressourcen in eine nahe Truhe", "deposit"},
                {"de_de", "nimm die Fackeln aus der Truhe", "withdraw_from_storage"},
                {"ru_ru", "Элли, нам не хватает железа для инструментов, добудь немного, пожалуйста", "get"},
                {"ru_ru", "поешь немного", "eat_food"},
                {"ru_ru", "убери ресурсы в ближайший сундук", "deposit"},
                {"zh_cn", "吃点东西", "eat_food"},
                {"zh_cn", "把资源放进旁边的箱子", "deposit"},
                {"zh_cn", "艾莉，出门前穿上这件护甲", "equip"},
                {"zh_cn", "获取地上掉落的木头", "pickup_drops"},
                {"zh_cn", "把门口的物品收集起来", "pickup_drops"},
                {"ar_sa", "ضع الموارد في صندوق قريب", "deposit"},
                {"ar_sa", "إيلي، ارتد هذا الدرع قبل الخروج", "equip"}
        }) {
            LocalizedAliasIndex index = catalog.index(control[0]);
            require(index != null, "Strong survey control pack unavailable: " + control[0]);
            RetrievalTurnSnapshot localized = RetrievalTurnSnapshot.available(englishSnapshot(0).ownerUuid(),
                    control[0], control[0], index.contentHash(),
                    CanonicalCommandContracts.canonicalCommandSetHash(), 0, false);
            RetrievalResult result = new ComposedToolRetriever(canonical, index, null, localized)
                    .retrieveWithConfidence(control[1], 12, null,
                            RetrievalConfidenceThresholds.defaults(), localized);
            RagPromptStateTransition state = active(result, true, "strong_survey_control",
                    canonical.getRegistry(), executor);
            if (result.confidence().weak() || state.mode() != RagPromptStateTransition.Mode.REDUCED_SUBSET
                    || !state.activePromptToolIds().contains(control[2])) {
                failures.add(control[0] + "/" + control[1] + ": " + result.confidence().reason());
            }
            assertRenderedState(state, executor);
        }
        require(failures.isEmpty(), "Correctly strong survey controls regressed: " + failures);
    }

    private static void sevenQueryReplay(ToolRetriever canonical, CommandExecutor executor) {
        List<String> queries = List.of(
                "ellie try building a new enchanting table setup at your new location",
                "build an enchanting table setup",
                "build enchanting setup",
                "maximum level enchanting station",
                "setup an enchanting table at your current location",
                "build a house",
                "come here");
        Character character = new Character(
                "fixture", "Luna", "Luna", "Hello", "Direct and helpful.", "", new String[0]);
        String emptyPrompt = Prompts.getAINPCSystemPromptWithValidCommandsBlock(character, "", "Owner");
        String fullPrompt = Prompts.getAINPCSystemPrompt(character, executor.allCommands(), "Owner");
        int beforeChars = fullPrompt.length() - emptyPrompt.length();
        int beforeUtf8 = utf8(fullPrompt) - utf8(emptyPrompt);
        for (int i = 0; i < queries.size(); i++) {
            RetrievalResult result = canonical.retrieveWithConfidence(
                    queries.get(i), 12, null, RetrievalConfidenceThresholds.defaults());
            require(!result.confidence().weak(), "supported replay became weak at row " + i);
            // Reconstruct the diagnosed legacy decision from unchanged RRF diagnostics. Measure its
            // full command block through the actual full-list renderer, with the identical base removed.
            require(result.confidence().scoreGapRatio() < 0.15,
                    "replay no longer exercises the old fused-gap rejection at row " + i);
            RagPromptStateTransition state = active(result, true, "first_pass", canonical.getRegistry(), executor);
            String expected = i == 6 ? "goto" : "build";
            require(state.activePromptToolIds().contains(expected), "expected command omitted at row " + i);
            require(state.activeRetrievalHits().stream().map(RetrievalHit::toolId).toList()
                            .equals(result.hits().stream().map(RetrievalHit::toolId).toList()),
                    "12-hit replay lost a candidate under the default budget at row " + i);
            if ("build".equals(expected)) {
                require(state.pendingValidCommandsBlock().contains("build <x> <y> <z> <facing> \"<what>\"")
                                && state.pendingValidCommandsBlock().contains(
                                        "build 120 64 -30 north \"maximum level enchanting station\""),
                        "first-attempt build grammar was omitted");
            }
            assertRenderedState(state, executor);
            assertTransmittedState(state, executor, "x".repeat(25_000),
                    Prompts.getAINPCSystemPromptNoCommandsBlock(character, "Owner"));
            require(state.pendingValidCommandsBlock().length() < beforeChars,
                    "bounded replay did not reduce command-block characters");
            System.out.println("RagPromptReplay row=" + (i + 1)
                    + " legacyDecision=FULL_LIST legacyIds=" + executor.allCommands().size()
                    + " legacyBlockChars=" + beforeChars + " legacyBlockUtf8=" + beforeUtf8
                    + " decision=" + state.mode() + " weak=" + result.confidence().weak()
                    + " ids=" + state.activePromptToolIds().size()
                    + " blockChars=" + state.pendingValidCommandsBlock().length()
                    + " blockUtf8=" + utf8(state.pendingValidCommandsBlock())
                    + " expected=" + expected + " retained=true");
        }
    }

    private static void emptyAndCachePaths(ToolRetriever canonical, CommandExecutor executor) {
        RetrievalResult empty = canonical.retrieveWithConfidence(
                "xyzzy_nonexistent_q", 12, null, RetrievalConfidenceThresholds.defaults());
        require(empty.hits().isEmpty() && empty.confidence().weak(), "empty query fixture changed");
        // The compatibility setter cannot disable the user-requested full fallback.
        Player2ServerConfigHolder.get().setRagFallbackToFullList(false);
        require(Player2ServerConfigHolder.get().isRagFallbackToFullList(), "legacy flag suppressed full fallback");
        for (boolean legacyFallback : List.of(true)) {
            for (RetrievalResult result : new RetrievalResult[]{empty, null}) {
                RagPromptStateTransition state = active(result, legacyFallback,
                        "empty_or_unavailable", null, executor);
                require(state.mode() == RagPromptStateTransition.Mode.FULL_LIST
                                && state.activePromptToolIds().equals(CanonicalCommandContracts.expectedLiveIds()),
                        "empty/unavailable RAG must expose the full registered catalogue");
                assertRenderedState(state, executor);
                RagPromptStateTransition cachedFull = RagPromptStateTransition.fromCache(
                        state.cachedRetrievalHits(), state.cachedValidCommandsBlock(), state.cachedPromptIdHash(),
                        true, Set.of(), "full_cache").render(null, executor);
                require(cachedFull.mode() == RagPromptStateTransition.Mode.FULL_LIST
                                && cachedFull.activePromptToolIds().equals(state.activePromptToolIds()),
                        "full fallback cache collapsed to core controls");
            }
            RagPromptStateTransition missing = RagPromptStateTransition.fromCache(
                    List.of(new RetrievalHit("build", 1, 1, 1)), null, 99,
                    legacyFallback, CanonicalCommandContracts.expectedLiveIds(), "malformed_cache")
                    .render(null, executor);
            require(missing.mode() == RagPromptStateTransition.Mode.FULL_LIST,
                    "malformed cache suppressed the full fallback");
        }
        RagPromptStateTransition greeting = active(null, false, "greeting", null, executor);
        require(greeting.mode() == RagPromptStateTransition.Mode.ALWAYS_INCLUDE_ONLY
                        && greeting.activePromptToolIds().equals(RagPromptBuilder.ALWAYS_INCLUDE_IDS),
                "greeting unexpectedly expanded the catalogue");
        RagPromptStateTransition unavailable = active(null, true, "no_executor", null, null);
        require(unavailable.activePromptToolIds().isEmpty() && unavailable.fullCatalog() == null
                        && unavailable.pendingValidCommandsBlock().isEmpty(),
                "missing executor published fictional command authority");
        RetrievalResult result = canonical.retrieveWithConfidence(
                "build enchanting setup", 12, null, RetrievalConfidenceThresholds.defaults());
        RagPromptStateTransition first = active(result, true, "first_pass", canonical.getRegistry(), executor);
        RetrievalTurnSnapshot snapshot = englishSnapshot(0);
        RetrievalPromptCache cache = new RetrievalPromptCache();
        cache.put(snapshot, first.cachedRetrievalHits(), first.cachedValidCommandsBlock());
        for (String path : List.of("short_goal", "info_only", "retry", "unavailable_registry")) {
            RetrievalPromptCache.Entry entry = cache.get(snapshot);
            RagPromptStateTransition reused = RagPromptStateTransition.fromCache(
                    entry.hits(), entry.renderedValidCommands(), first.cachedPromptIdHash(),
                    true, CanonicalCommandContracts.expectedLiveIds(), path)
                    .render("unavailable_registry".equals(path) ? null : canonical.getRegistry(), executor);
            require(reused.activePromptToolIds().equals(first.activePromptToolIds()),
                    "cache/short/unavailable path drifted from the rendered set");
            assertRenderedState(reused, executor);
        }
    }

    private static void ambiguousAndMultipleIntent(ToolRetriever canonical, CommandExecutor executor) {
        RetrievalResult multiple = canonical.retrieveWithConfidence(
                "get wood logs and deposit to storage", 12, null, RetrievalConfidenceThresholds.defaults());
        RagPromptStateTransition state = active(multiple, true, "multiple_intent", canonical.getRegistry(), executor);
        require(state.activePromptToolIds().containsAll(Set.of("get", "deposit_to_storage")),
                "multiple-intent shortlist lost gather or deposit");

        RetrievalResult ambiguous = canonical.retrieveWithConfidence(
                "build or repair an enchanting station", 12, null, RetrievalConfidenceThresholds.defaults());
        state = active(ambiguous, true, "ambiguous", canonical.getRegistry(), executor);
        require(state.activePromptToolIds().containsAll(Set.of("build", "repair_structure")),
                "ambiguity must preserve useful alternatives");
        assertRenderedState(state, executor);

        RetrievalResult weak = canonical.retrieveWithConfidence(
                "mina j'ai besoin de tron d'arbre peut tu en recuperer",
                12, null, RetrievalConfidenceThresholds.defaults());
        require(weak.confidence().weak(), "unsupported English-lane phrase became confident");
        state = active(weak, true, "unsupported", canonical.getRegistry(), executor);
        assertRenderedState(state, executor);
        require(state.mode() == RagPromptStateTransition.Mode.FULL_LIST
                        && state.activePromptToolIds().size() == executor.allCommands().size()
                        && state.pendingValidCommandsBlock().contains("ask for clarification"),
                "weak unsuitable query failed to restore the catalogue or omitted truthful recovery");
    }

    private static void budgetAndMissingCommands(ToolMetadataRegistry registry, CommandExecutor executor) {
        List<ToolDocument> oversizedDocuments = new ArrayList<>(registry.values());
        oversizedDocuments.removeIf(document -> document.id().equals("build"));
        ToolDocument original = registry.getDocument("build");
        oversizedDocuments.add(new ToolDocument(original.id(), original.name(), original.description(),
                "OVERSIZED_OPTIONAL_METADATA".repeat(1500), List.of(), List.of(), original.categoryTags()));
        ToolMetadataRegistry oversized = ToolMetadataRegistry.create(oversizedDocuments);
        List<RetrievalHit> candidates = new ArrayList<>();
        candidates.add(new RetrievalHit("build", 1.0, 1, 1));
        registry.documents().keySet().stream().filter(id -> !id.equals("build"))
                .forEach(id -> candidates.add(new RetrievalHit(id, 0.5, 2, 2)));
        candidates.add(0, new RetrievalHit("missing_registered_command", 2, 1, 1));
        // The highest-ranked unrenderable block must not advertise authority or prevent later blocks.
        executor.registerNewCommand(new Command("oversized_command", "x".repeat(24_000)) {
            @Override protected void call(PlayerEngineController mod, ArgParser parser) {}
        });
        candidates.add(0, new RetrievalHit("oversized_command", 3, 1, 1));
        for (String compact : List.of("true", "false")) {
            System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, compact);
            for (boolean deep : List.of(false, true)) {
                Player2ServerConfigHolder.get().setEnableDeepCheckRephrase(deep);
                RetrievalResult synthetic = new RetrievalResult(candidates,
                        new RetrievalConfidence(3, 2, 0.33, 1, false, false, RetrievalConfidence.REASON_STRONG));
                RagPromptStateTransition state = active(synthetic, true, "budget", oversized, executor);
                assertRenderedState(state, executor);
                require(state.activePromptToolIds().contains("build")
                                && state.activePromptToolIds().containsAll(RagPromptBuilder.ALWAYS_INCLUDE_IDS)
                                && !state.activePromptToolIds().contains("oversized_command")
                                && !state.activePromptToolIds().contains("missing_registered_command"),
                        "budget/missing executor authority mismatch");
                require(!state.pendingValidCommandsBlock().contains("OVERSIZED_OPTIONAL_METADATA")
                                && state.pendingValidCommandsBlock().contains("omitted to fit")
                                && state.pendingValidCommandsBlock().contains("build <x> <y> <z> <facing> \"<what>\""),
                        "oversized optional metadata removed essential grammar or leaked through");
                require(!deep || state.pendingValidCommandsBlock().contains("rag_deepsearch:"),
                        "budget displaced the reserved deep-search footer");
                require(RagPromptStateTransition.commandNeedsPostDecisionRetry(
                                state.activePromptToolIds(), "oversized_command"),
                        "omitted command must remain eligible for bounded retry");
                RagPromptStateTransition reuse = RagPromptStateTransition.fromCache(
                        state.cachedRetrievalHits(), state.cachedValidCommandsBlock(),
                        state.cachedPromptIdHash(), true, Set.of("oversized_command"), "cached_budget")
                        .render(oversized, executor);
                assertRenderedState(reuse, executor);
                require(reuse.activePromptToolIds().equals(state.activePromptToolIds()),
                        "cached budget omissions gained authority");
            }
        }
        CommandExecutor shortCommands = new CommandExecutor(null);
        List<RetrievalHit> shortHits = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            String id = "tiny_" + i;
            shortCommands.registerNewCommand(new Command(id, "short command") {
                @Override protected void call(PlayerEngineController mod, ArgParser parser) {}
            });
            shortHits.add(new RetrievalHit(id, 1, 1, 1));
        }
        // Force count, rather than character, pressure so the virtual command cannot hide as #26.
        Player2ServerConfigHolder.get().setEnableDeepCheckRephrase(true);
        RagPromptBuilder.RenderedPrompt counted = RagPromptBuilder.renderValidCommands(
                null, shortHits, shortCommands, Set.of());
        require(counted.toolIds().size() == RagPromptBuilder.MAX_INJECTED_COMMANDS - 1
                        && counted.block().lines().filter(line -> line.matches("[a-z0-9_.-]+: .*")).count()
                        == RagPromptBuilder.MAX_INJECTED_COMMANDS,
                "virtual deep-search command must consume one total-count slot");
        System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, "true");
        Player2ServerConfigHolder.get().setEnableDeepCheckRephrase(false);
    }

    private static void localeAndLearnedBoundaries(ToolRetriever canonical, CommandExecutor executor) {
        var loaded = ProductionLocaleCatalogLoader.load(RagPromptStateTransitionSelfTest.class.getClassLoader());
        LocalizedAliasIndex french = loaded.index("fr_fr");
        require(french != null, "French production pack unavailable to offline fixture");
        RetrievalTurnSnapshot localized = RetrievalTurnSnapshot.available(englishSnapshot(0).ownerUuid(),
                "fr_fr", "fr_fr", french.contentHash(), CanonicalCommandContracts.canonicalCommandSetHash(), 0, false);
        ComposedToolRetriever service = new ComposedToolRetriever(canonical, french, null, localized);
        for (String miss : List.of("maria et mina couper du bois svp", "mina maria couper avec les main",
                "oui mina coupon du bois", "couper du bois")) {
            RetrievalResult missed = service.retrieveWithConfidence(miss, 12, null,
                    RetrievalConfidenceThresholds.defaults(), localized);
            require(missed.hits().isEmpty(), "French failure fixture no longer exercises a miss");
            RagPromptStateTransition fallbackState = active(missed, true, "french_miss", canonical.getRegistry(), executor);
            require(fallbackState.mode() == RagPromptStateTransition.Mode.FULL_LIST
                            && fallbackState.activePromptToolIds().equals(CanonicalCommandContracts.expectedLiveIds())
                            && fallbackState.activePromptToolIds().contains("get"),
                    "French woodcutting miss did not expose the complete executable catalogue");
            assertRenderedState(fallbackState, executor);
        }
        String alias = french.commands().get("get").aliases().get(0).text();
        RetrievalResult exact = service.retrieveWithConfidence(alias, 12, null,
                RetrievalConfidenceThresholds.defaults(), localized);
        require(exact.hits().get(0).exactAuthority()
                        && exact.hits().get(0).evidenceKind() == RetrievalEvidenceKind.CURATED_EXACT,
                "curated exact authority changed");
        require(active(exact, true, "localized", canonical.getRegistry(), executor)
                .activePromptToolIds().contains("get"), "localized exact command omitted");

        String learnedPhrase = "zqxv qlmn prst";
        RetrievalTurnSnapshot ordinary = englishSnapshot(3);
        LearnedAliasIndex learned = LearnedAliasIndex.create(ordinary.ownerUuid(), "en_us", 3, List.of(
                new LearnedAliasIndex.Entry(ordinary.ownerUuid(), "en_us", "deposit", List.of(learnedPhrase))));
        service = new ComposedToolRetriever(canonical, null, learned, ordinary);
        RetrievalResult learnedResult = service.retrieveWithConfidence(
                learnedPhrase, 12, null, RetrievalConfidenceThresholds.defaults(), ordinary);
        require(learnedResult.confidence().weak() && !learnedResult.hits().get(0).exactAuthority()
                        && learnedResult.hits().get(0).evidenceKind() == RetrievalEvidenceKind.LEARNED,
                "learned-only evidence gained confidence or exact authority");
        assertRenderedState(active(learnedResult, true, "learned", canonical.getRegistry(), executor), executor);

        RetrievalTurnSnapshot fallback = RetrievalTurnSnapshot.withEnglishFallback(ordinary.ownerUuid(), "fr_fr",
                RetrievalFailureReason.PACK_UNAVAILABLE.code(), CanonicalCommandContracts.canonicalCommandSetHash(),
                3, false);
        service = new ComposedToolRetriever(canonical, null, learned, fallback);
        RetrievalResult result = service.retrieveWithConfidence(
                learnedPhrase, 12, null, RetrievalConfidenceThresholds.defaults(), fallback);
        require(result.hits().stream().noneMatch(hit -> hit.evidenceKind() == RetrievalEvidenceKind.LEARNED),
                "pack fallback retained learned locale authority");
        assertRenderedState(active(result, true, "locale_fallback", canonical.getRegistry(), executor), executor);
    }

    private static void frenchWoodcuttingRegression(ToolRetriever canonical, CommandExecutor executor) {
        var catalog = ProductionLocaleCatalogLoader.load(RagPromptStateTransitionSelfTest.class.getClassLoader());
        LocalizedAliasIndex french = catalog.index("fr_fr");
        require(french != null, "French production pack unavailable to woodcutting regression");
        RetrievalTurnSnapshot localized = RetrievalTurnSnapshot.available(englishSnapshot(0).ownerUuid(),
                "fr_fr", "fr_fr", french.contentHash(), CanonicalCommandContracts.canonicalCommandSetHash(), 0, false);
        ComposedToolRetriever service = new ComposedToolRetriever(canonical, french, null, localized);

        for (String query : List.of(
                "helveta coupe du bois stp", "kali coupe du bois stp", "sally coupe du bois stp")) {
            RetrievalResult result = service.retrieveWithConfidence(query, 12, null,
                    RetrievalConfidenceThresholds.defaults(), localized);
            RagPromptStateTransition state = active(result, true, "french_woodcutting", canonical.getRegistry(), executor);
            boolean soleStrongHarvest = result.hits().size() == 1
                    && "harvest_farm".equals(result.hits().get(0).toolId())
                    && !result.confidence().weak();
            require(!soleStrongHarvest, "French wood request became a strong sole harvest_farm match");
            require(state.activePromptToolIds().contains("get"),
                    "French wood request did not expose get through prompt-state selection");
            assertRenderedState(state, executor);
            printFrenchWoodcuttingCase(query, result, state);
        }

        String harvestQuery = "récolte les cultures mûres";
        RetrievalResult harvest = service.retrieveWithConfidence(harvestQuery, 12, null,
                RetrievalConfidenceThresholds.defaults(), localized);
        RagPromptStateTransition harvestState = active(
                harvest, true, "french_harvest", canonical.getRegistry(), executor);
        boolean strongHarvestConfidence = !harvest.confidence().weak()
                && (RetrievalConfidence.REASON_STRONG.equals(harvest.confidence().reason())
                || RetrievalConfidence.REASON_CURATED_EXACT.equals(harvest.confidence().reason()));
        require(!harvest.hits().isEmpty() && "harvest_farm".equals(harvest.hits().get(0).toolId())
                        && strongHarvestConfidence,
                "French mature-crops request lost strong harvest_farm retrieval");
        require(harvestState.mode() == RagPromptStateTransition.Mode.REDUCED_SUBSET
                        && harvestState.activePromptToolIds().contains("harvest_farm"),
                "French mature-crops shortlist did not expose harvest_farm");
        assertRenderedState(harvestState, executor);
        printFrenchWoodcuttingCase(harvestQuery, harvest, harvestState);

        String formerAliasQuery = "coupe le haut des cannes à sucre";
        RetrievalResult formerAlias = service.retrieveWithConfidence(formerAliasQuery, 12, null,
                RetrievalConfidenceThresholds.defaults(), localized);
        RagPromptStateTransition formerAliasState = active(
                formerAlias, true, "french_former_harvest_alias", canonical.getRegistry(), executor);
        assertRenderedState(formerAliasState, executor);
        printFrenchWoodcuttingCase(formerAliasQuery, formerAlias, formerAliasState);
    }

    private static void printFrenchWoodcuttingCase(
            String query, RetrievalResult result, RagPromptStateTransition state) {
        String hits = result.hits().stream().map(hit -> hit.toolId() + ":" + hit.evidenceKind())
                .collect(Collectors.joining(","));
        System.out.println("FRENCH_WOODCUTTING_CASE query=\"" + query + "\" hits=[" + hits
                + "] confidence=" + result.confidence().reason() + "/weak=" + result.confidence().weak()
                + " mode=" + state.mode() + " exposed=" + state.activePromptToolIds().stream().sorted()
                        .collect(Collectors.joining(",")));
    }

    private static RetrievalTurnSnapshot englishSnapshot(long revision) {
        return RetrievalTurnSnapshot.available(new UUID(0, 7), "en_us", "en_us",
                RetrievalPromptCacheKey.EMPTY_HASH, CanonicalCommandContracts.canonicalCommandSetHash(),
                revision, false);
    }

    private static void finalRequestEnvelope(ToolRetriever canonical, CommandExecutor executor) {
        Character character = new Character("fixture", "Luna", "Luna", "Hello",
                "Direct and helpful.", "", new String[0]);
        String escaped = ("\"\\\n\t" + (char) 0 + "😀").repeat(4_000);
        for (String compact : List.of("true", "false")) {
            System.setProperty(Prompts.AI_NPC_PROMPT_COMPACT_PROPERTY, compact);
            for (boolean deep : List.of(false, true)) {
                Player2ServerConfigHolder.get().setEnableDeepCheckRephrase(deep);
                String base = Prompts.getAINPCSystemPromptNoCommandsBlock(character, "Owner");
                RetrievalResult result = canonical.retrieveWithConfidence("build enchanting setup",
                        12, null, RetrievalConfidenceThresholds.defaults());
                RagPromptStateTransition first = active(result, true, "live", canonical.getRegistry(), executor);
                for (String path : List.of("live", "cache", "retry", "full", "full_retry")) {
                    RagPromptStateTransition state = "cache".equals(path)
                            ? RagPromptStateTransition.fromCache(first.cachedRetrievalHits(),
                                    first.cachedValidCommandsBlock(), first.cachedPromptIdHash(), true, Set.of(), path)
                                    .render(canonical.getRegistry(), executor)
                            : active(path.startsWith("full") ? null : result, true, path, canonical.getRegistry(), executor);
                    assertTransmittedState(state, executor, "x".repeat(25_000), base);
                    assertTransmittedState(state, executor, escaped, base);
                }
            }
        }
        // The mandatory command envelope cannot fit next to this maximum-size system prompt.
        // The actual dispatch guard must reject it, then clear all previously prepared authority.
        RagPromptStateTransition prepared = active(canonical.retrieveWithConfidence(
                "build enchanting setup", 12, null, RetrievalConfidenceThresholds.defaults()),
                true, "budget_failure", canonical.getRegistry(), executor);
        ConversationHistory history = new ConversationHistory("s".repeat(LogEgressGuard.MAX_MODEL_MESSAGE_CHARS));
        history.addUserMessage("build enchanting setup", null);
        ConversationHistory wrapped = history.copyThenWrapLatestWithStatus("{}", "{}", null,
                Optional.empty(), Optional.of(prepared.pendingValidCommandsBlock()));
        JsonArray request = LogEgressGuard.cappedMessages(wrapped.getListJSON(), "RAG minimum envelope regression");
        require(!LogEgressGuard.retainsCommandBlock(request, prepared.pendingValidCommandsBlock()),
                "minimum-envelope failure did not reject dispatch");
        RagPromptStateTransition rejected = RagPromptStateTransition.requestBudgetFailure();
        require(rejected.activePromptToolIds().isEmpty() && rejected.activeRetrievalHits().isEmpty()
                        && rejected.cachedRetrievalHits().isEmpty() && rejected.cachedPromptIdHash() == 0
                        && rejected.cachedValidCommandsBlock() == null && rejected.pendingValidCommandsBlock() == null,
                "rejected request retained stale active/cache command authority");
        fullCatalogTrustBoundary(executor);
    }

    private static void assertTransmittedState(RagPromptStateTransition state, CommandExecutor executor,
                                               String userText, String staticBase) {
        ConversationHistory history = new ConversationHistory(staticBase);
        history.addUserMessage(userText, null);
        ConversationHistory wrapped = history.copyThenWrapLatestWithStatus(
                "world " + "w".repeat(8_000), "agent \"position\" " + "a".repeat(8_000), null,
                Optional.of("Keep the current action truthful."), Optional.of(state.pendingValidCommandsBlock()),
                Optional.of("memory " + "m".repeat(2_000)), Optional.of("neutral"), Optional.of("additional context"),
                state.fullCatalog());
        JsonArray request = wrapped.getCappedMessages("RAG full decision regression");
        require(LogEgressGuard.retainsCommandBlock(request, state.pendingValidCommandsBlock()),
                "wrapper or final request cap removed/partially truncated published command syntax");
        int totalChars = 0;
        for (var message : request) totalChars += message.getAsJsonObject().get("content").getAsString().length();
        int allowance = state.fullCatalog() == null ? 0 : RagPromptBuilder.MAX_FULL_CATALOG_JSON_CHARS;
        require(totalChars <= LogEgressGuard.MAX_CHAT_COMPLETION_CONTENT_CHARS + allowance
                        && request.size() <= LogEgressGuard.MAX_CHAT_COMPLETION_MESSAGES,
                "preserving syntax escaped the request cap");
        JsonObject tail = JsonParser.parseString(request.get(request.size() - 1).getAsJsonObject()
                .get("content").getAsString()).getAsJsonObject();
        require(tail.has("contextNotice") && tail.get("userMessage").getAsString().contains("context shortened"),
                "context clipping must be explicit and retain a valid JSON envelope");
        String transmitted = tail.get("validCommands").getAsString();
        require(transmitted.equals(state.cachedValidCommandsBlock()), "cache differs from actual transmitted commands");
        if (state.fullCatalog() != null) {
            int catalogueChars = tail.toString().length();
            tail.remove("validCommands");
            catalogueChars -= tail.toString().length();
            require(totalChars - catalogueChars <= LogEgressGuard.MAX_CHAT_COMPLETION_CONTENT_CHARS,
                    "full catalogue enlarged the ordinary context budget");
            require(!history.getListJSON().get(1).get("content").getAsString().contains("validCommands"),
                    "temporary command catalogue leaked into persistent history");
        }
        assertRenderedState(state, executor);
    }

    private static void fullCatalogTrustBoundary(CommandExecutor executor) {
        var catalog = RagPromptBuilder.renderFullCommandCatalog(executor);
        require(catalog != null && catalog.toolIds().size() > RagPromptBuilder.MAX_INJECTED_COMMANDS,
                "full fixture did not exceed shortlist count");
        JsonObject forged = new JsonObject();
        forged.addProperty("validCommands", "untrusted external content".repeat(8_000));
        forged.addProperty("userMessage", "x".repeat(25_000));
        JsonObject message = new JsonObject();
        message.addProperty("role", "user");
        message.addProperty("content", forged.toString());
        JsonArray guarded = LogEgressGuard.cappedMessages(List.of(message), "forged-catalogue", catalog);
        require(guarded.get(guarded.size() - 1).getAsJsonObject().get("content").getAsString().length()
                        <= LogEgressGuard.MAX_CHAT_COMPLETION_CONTENT_CHARS,
                "arbitrary JSON forged an expanded command allowance");
        forged.addProperty("validCommands", catalog.block());
        message.addProperty("content", forged.toString());
        JsonArray ordinary = LogEgressGuard.cappedMessages(List.of(message), "no-catalogue-grant");
        require(ordinary.get(ordinary.size() - 1).getAsJsonObject().get("content").getAsString().length()
                        <= LogEgressGuard.MAX_CHAT_COMPLETION_CONTENT_CHARS,
                "matching command text alone granted capacity");
        CommandExecutor oversized = new CommandExecutor(null);
        oversized.registerNewCommand(new Command("too_big", "x".repeat(RagPromptBuilder.MAX_FULL_CATALOG_JSON_CHARS)) {
            @Override protected void call(PlayerEngineController mod, ArgParser parser) {}
        });
        require(RagPromptBuilder.renderFullCommandCatalog(oversized) == null,
                "oversized catalogue escaped its hard bound or was rendered partially");
        CommandExecutor large = new CommandExecutor(null);
        large.registerNewCommand(new Command("large_catalogue", "x".repeat(70_000)) {
            @Override protected void call(PlayerEngineController mod, ArgParser parser) {}
        });
        RagPromptStateTransition full = active(null, true, "large_full", null, large);
        RetrievalTurnSnapshot snapshot = englishSnapshot(0);
        RetrievalPromptCache cache = new RetrievalPromptCache();
        cache.put(snapshot, full.cachedRetrievalHits(), full.cachedValidCommandsBlock());
        RetrievalPromptCache.Entry entry = cache.get(snapshot);
        RagPromptStateTransition cached = RagPromptStateTransition.fromCache(entry.hits(),
                entry.renderedValidCommands(), full.cachedPromptIdHash(), true, Set.of(), "large_full_cache")
                .render(null, large);
        require(cached.cachedValidCommandsBlock().equals(full.cachedValidCommandsBlock()),
                "valid full catalogue above64KiB failed cache reuse");
        assertTransmittedState(cached, large, "x".repeat(25_000), "Code-owned catalogue regression.");
    }

    private static RagPromptStateTransition active(RetrievalResult result, boolean legacyFallback,
                                                   String source, ToolMetadataRegistry registry,
                                                   CommandExecutor executor) {
        return RagPromptStateTransition.fromActiveResult(result, legacyFallback,
                CanonicalCommandContracts.expectedLiveIds(), Set.of("unrendered_candidate"), source)
                .render(registry, executor);
    }

    private static void assertRenderedState(RagPromptStateTransition state, CommandExecutor executor) {
        String block = state.pendingValidCommandsBlock();
        boolean full = state.mode() == RagPromptStateTransition.Mode.FULL_LIST;
        require(block != null && (full
                        ? state.fullCatalog() != null && state.activePromptToolIds().size() == executor.allCommands().size()
                        : block.length() <= RagPromptBuilder.MAX_VALID_COMMANDS_CHARS
                                && state.activePromptToolIds().size() <= RagPromptBuilder.MAX_INJECTED_COMMANDS),
                "RAG prompt escaped its count/character limits");
        Set<String> allExposedIds = block.lines()
                .filter(line -> line.matches("[a-z0-9_.-]+: .*"))
                .map(line -> line.substring(0, line.indexOf(':')))
                .collect(Collectors.toSet());
        require(full || allExposedIds.size() <= RagPromptBuilder.MAX_INJECTED_COMMANDS,
                "virtual commands must count toward the total command ceiling");
        Set<String> actualIds = allExposedIds.stream().filter(id -> !RagDeepSearchCommands.isMetaCommandId(id))
                .collect(Collectors.toSet());
        require(actualIds.equals(state.activePromptToolIds()), "exposed IDs differ from rendered command blocks");
        require(state.activeRetrievalHits().equals(state.cachedRetrievalHits())
                        && state.cachedValidCommandsBlock().equals(block)
                        && state.cachedPromptIdHash() == actualIds.hashCode(),
                "cache differs from the published command set");
        for (RetrievalHit hit : state.activeRetrievalHits()) {
            require(actualIds.contains(hit.toolId()), "unrendered hit retained active/cache authority");
        }
        for (String id : actualIds) {
            require(executor.get(id) != null && block.contains("  syntax: " + executor.get(id).getHelpRepresentation()),
                    "rendered command lost complete executable syntax");
        }
    }

    /** Instantiate exactly the canonical registration classes, including the non-retrievable continuation. */
    static CommandExecutor liveCommands() {
        CommandExecutor executor = new CommandExecutor(null);
        CanonicalCommandContracts.all().values().forEach(intent ->
                register(executor, intent.registrationClass(), intent.contractSources()));
        CanonicalCommandContracts.registeredNonRetrievable().values().forEach(intent ->
                register(executor, intent.registrationClass(), intent.contractSources()));
        require(executor.allCommands().stream().map(Command::getName).collect(Collectors.toSet())
                        .equals(CanonicalCommandContracts.expectedLiveIds()),
                "offline executor differs from the live registration contract");
        return executor;
    }

    private static void register(CommandExecutor executor, String simpleName, List<String> sources) {
        String source = sources.stream().filter(path -> path.endsWith("/" + simpleName + ".java"))
                .findFirst().orElseThrow();
        String className = source.substring("common/src/main/java/".length(), source.length() - 5)
                .replace('/', '.');
        try {
            executor.registerNewCommand((Command) Class.forName(className).getConstructor().newInstance());
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("Could not instantiate command fixture " + simpleName, failure);
        }
    }

    private static int utf8(String text) { return text.getBytes(StandardCharsets.UTF_8).length; }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
