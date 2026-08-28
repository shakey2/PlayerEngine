package com.player2.playerengine.retrieval.locale;

import com.player2.playerengine.player2api.network.CommandLocaleHintPacket;
import com.player2.playerengine.player2api.network.CommandLocaleHintStore;
import com.player2.playerengine.retrieval.ComposedToolRetriever;
import com.player2.playerengine.retrieval.RetrievalConfidence;
import com.player2.playerengine.retrieval.RetrievalConfidenceThresholds;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.RetrievalPromptCacheKey;
import com.player2.playerengine.retrieval.RetrievalResult;
import com.player2.playerengine.retrieval.RetrievalTurnCoordinator;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;
import com.player2.playerengine.retrieval.SeedToolMetadata;
import com.player2.playerengine.retrieval.ToolMetadataRegistry;
import com.player2.playerengine.retrieval.ToolRetriever;
import com.player2.playerengine.retrieval.learning.LearnedAliasIndex;

import java.util.List;
import java.util.UUID;

/** Environment-free policy checks for precedence, isolation, and immutable turn fences. */
public final class CommandLocalePolicySelfTest {
    private static volatile ProductionLocaleCatalogLoader.LoadResult loaded;

    private CommandLocalePolicySelfTest() {}

    public static void runAll() {
        loaded = ProductionLocaleCatalogLoader.load(CommandLocalePolicySelfTest.class.getClassLoader());
        preHintIsEnglish();
        unsupportedHintIsEnglish();
        invalidPersistedValueForcesEnglish();
        explicitBeatsHintAndPersists();
        interleavedOwnersAndLearnedLanes();
        frozenSnapshotSurvivesPreferenceAndHintChange();
        killSwitchChangesNextTurnOnly();
    }

    public static void preHintIsEnglish() {
        CommandLocalePolicy.Resolution result = CommandLocalePolicy.resolve(UUID.randomUUID(),
                "follow_minecraft", null, true, loaded, 0);
        if (!"en_us".equals(result.activeLocale())
                || !RetrievalPromptCacheKey.AVAILABLE.equals(result.reason())
                || !result.learningAllowed()
                || !result.snapshot().learningAllowed()) {
            throw new AssertionError("pre-hint policy is not English");
        }
    }

    public static void unsupportedHintIsEnglish() {
        CommandLocalePolicy.Resolution result = CommandLocalePolicy.resolve(UUID.randomUUID(),
                "follow_minecraft", "xx_zz", true, loaded, 0);
        if (!"en_us".equals(result.activeLocale())
                || !RetrievalFailureReason.CLIENT_LOCALE_UNSUPPORTED.code().equals(result.reason())
                || !RetrievalFailureReason.CLIENT_LOCALE_UNSUPPORTED.code().equals(
                        result.snapshot().packStatusReason())
                || !result.snapshot().isEnglishFallback()) {
            throw new AssertionError("unsupported hint was not bounded");
        }
    }

    public static void invalidPersistedValueForcesEnglish() {
        CommandLocalePolicy.Resolution result = CommandLocalePolicy.resolve(UUID.randomUUID(),
                "stale_legacy_locale", "fr_fr", true, loaded, 0);
        if (!"en_us".equals(result.activeLocale())
                || !RetrievalFailureReason.PERSISTED_LOCALE_INVALID.code().equals(result.reason())
                || !RetrievalFailureReason.PERSISTED_LOCALE_INVALID.code().equals(
                        result.snapshot().packStatusReason())
                || !result.snapshot().isEnglishFallback()
                || result.followsMinecraft() || result.learningAllowed()) {
            throw new AssertionError("invalid persisted locale did not fence the client hint");
        }
    }

    public static void explicitBeatsHintAndPersists() {
        UUID owner = UUID.randomUUID();
        CommandLocaleHintStore.accept(owner, new CommandLocaleHintPacket("de_de", 1));
        CommandLocalePolicy.Resolution first = CommandLocalePolicy.resolve(owner,
                "fr_fr", CommandLocaleHintStore.get(owner), true, loaded, 0);
        if (!"fr_fr".equals(first.selectedLocale())) throw new AssertionError("explicit locale lost");
        CommandLocaleHintStore.clear(owner);
        CommandLocalePolicy.Resolution reconnected = CommandLocalePolicy.resolve(owner,
                "fr_fr", CommandLocaleHintStore.get(owner), true, loaded, 0);
        if (!"fr_fr".equals(reconnected.selectedLocale())
                || !"fr_fr".equals(reconnected.activeLocale())) {
            throw new AssertionError("explicit locale did not survive session reconnect");
        }
    }

    public static void interleavedOwnersAndLearnedLanes() {
        UUID firstOwner = UUID.randomUUID();
        UUID secondOwner = UUID.randomUUID();
        CommandLocaleHintStore.accept(firstOwner, new CommandLocaleHintPacket("fr_fr", 1));
        CommandLocaleHintStore.accept(secondOwner, new CommandLocaleHintPacket("de_de", 1));
        if (!"fr_fr".equals(CommandLocaleHintStore.get(firstOwner))
                || !"de_de".equals(CommandLocaleHintStore.get(secondOwner))) {
            throw new AssertionError("owner hint state leaked");
        }

        CommandLocalePolicy.Resolution firstResolution = CommandLocalePolicy.resolve(firstOwner,
                "fr_fr", CommandLocaleHintStore.get(firstOwner), true, loaded, 3);
        CommandLocalePolicy.Resolution secondResolution = CommandLocalePolicy.resolve(secondOwner,
                "fr_fr", CommandLocaleHintStore.get(secondOwner), true, loaded, 3);
        LearnedAliasIndex firstLearned = LearnedAliasIndex.create(firstOwner, "fr_fr", 3, List.of(
                new LearnedAliasIndex.Entry(firstOwner, "fr_fr", "get", List.of("zowneralpha"))));
        LearnedAliasIndex secondLearned = LearnedAliasIndex.create(secondOwner, "fr_fr", 3, List.of(
                new LearnedAliasIndex.Entry(secondOwner, "fr_fr", "deposit", List.of("zownerbeta"))));
        ToolRetriever canonical = ToolRetriever.buildInMemory(
                ToolMetadataRegistry.create(SeedToolMetadata.retrievable()));
        ComposedToolRetriever first = new ComposedToolRetriever(canonical, loaded.index("fr_fr"),
                firstLearned, firstResolution.snapshot());
        ComposedToolRetriever second = new ComposedToolRetriever(canonical, loaded.index("fr_fr"),
                secondLearned, secondResolution.snapshot());
        for (int i = 0; i < 20; i++) {
            RetrievalResult firstHit = first.retrieveWithConfidence("zowneralpha", 3, null,
                    RetrievalConfidenceThresholds.defaults(), firstResolution.snapshot());
            if (firstHit.hits().isEmpty() || !"get".equals(firstHit.hits().get(0).toolId())
                    || !RetrievalConfidence.REASON_LEARNED_ONLY.equals(firstHit.confidence().reason())) {
                throw new AssertionError("first owner learned lane changed while interleaved");
            }
            RetrievalResult noLeak = second.retrieveWithConfidence("zowneralpha", 3, null,
                    RetrievalConfidenceThresholds.defaults(), secondResolution.snapshot());
            if (!noLeak.hits().isEmpty()) {
                throw new AssertionError("learned alias leaked across owners");
            }
        }
        CommandLocaleHintStore.clear(firstOwner);
        CommandLocaleHintStore.clear(secondOwner);
    }

    public static void frozenSnapshotSurvivesPreferenceAndHintChange() {
        UUID owner = UUID.randomUUID();
        RetrievalTurnCoordinator coordinator = RetrievalTurnCoordinator.begin(
                owner, "fr_fr", "de_de", true, loaded, 6);
        RetrievalTurnSnapshot frozen = coordinator.snapshot();
        ToolRetriever canonical = ToolRetriever.buildInMemory(
                ToolMetadataRegistry.create(SeedToolMetadata.retrievable()));
        ComposedToolRetriever service = new ComposedToolRetriever(
                canonical, loaded.index("fr_fr"), null, frozen);
        String query = loaded.index("fr_fr").commands().get("get").aliases().get(0).text();
        RetrievalResult first = service.retrieveWithConfidence(query, 3, null,
                RetrievalConfidenceThresholds.defaults(), frozen);
        if (first.hits().isEmpty()) throw new AssertionError("frozen turn could not retrieve");

        CommandLocalePolicy.Resolution next = CommandLocalePolicy.resolve(
                owner, "de_de", "zh_cn", true, loaded, 7);
        if (!frozen.equals(coordinator.snapshot()) || !coordinator.accepts(frozen)
                || coordinator.accepts(next.snapshot())) {
            throw new AssertionError("mid-turn preference/hint change mutated the frozen snapshot");
        }
        RetrievalResult stale = service.retrieveWithConfidence(query, 3, null,
                RetrievalConfidenceThresholds.defaults(), next.snapshot());
        if (!stale.hits().isEmpty()
                || !RetrievalFailureReason.CACHE_PROVENANCE_MISMATCH.code().equals(
                        stale.confidence().reason())) {
            throw new AssertionError("mid-turn service accepted next-turn provenance");
        }
    }

    public static void killSwitchChangesNextTurnOnly() {
        UUID owner = UUID.randomUUID();
        RetrievalTurnCoordinator inFlight = RetrievalTurnCoordinator.begin(
                owner, "fr_fr", "fr_fr", true, loaded, 9);
        RetrievalTurnSnapshot active = inFlight.snapshot();
        CommandLocalePolicy.Resolution disabled = CommandLocalePolicy.resolve(
                owner, "fr_fr", "fr_fr", false, loaded, 9);
        if (!active.equals(inFlight.snapshot()) || !active.isAvailableLocalizedPack()
                || !disabled.isFallback()
                || !RetrievalFailureReason.KILL_SWITCH_ENGLISH.code().equals(disabled.reason())) {
            throw new AssertionError("kill switch changed the in-flight turn");
        }
        CommandLocalePolicy.Resolution restored = CommandLocalePolicy.resolve(
                owner, "fr_fr", "fr_fr", true, loaded, 9);
        if (!"fr_fr".equals(restored.activeLocale()) || !restored.learningAllowed()) {
            throw new AssertionError("kill switch did not preserve preference/data for a later turn");
        }
    }
}
