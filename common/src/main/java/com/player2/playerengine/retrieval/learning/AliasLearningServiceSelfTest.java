package com.player2.playerengine.retrieval.learning;

import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.RetrievalTurnSnapshot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Environment-free v2 learning/quarantine/reset checks. */
public final class AliasLearningServiceSelfTest {
    private AliasLearningServiceSelfTest() {}

    public static void runAll() {
        try {
            quarantineAndAllLocaleReset();
            fallbackNeverLearnsAsEnglish();
            invalidPartitionSetsFailClosed();
        } catch (Exception failure) {
            throw new AssertionError("learned v2 self-test failed", failure);
        }
    }

    public static void quarantineAndAllLocaleReset() throws Exception {
        Path root = Files.createTempDirectory("playerengine-learned-v2-");
        UUID owner = UUID.randomUUID();
        Path legacy = root.resolve(LearnedAliasStoreV2.LEGACY_FILE_NAME);
        Files.writeString(legacy, "{\"schemaVersion\":1}");
        LearnedAliasStoreV2.ReadResult quarantined = LearnedAliasStoreV2.load(root, owner);
        if (!"LEARNED_LEGACY_QUARANTINED".equals(quarantined.reason())
                || !Files.exists(root.resolve(LearnedAliasStoreV2.QUARANTINE_FILE_NAME))) {
            throw new AssertionError("legacy learned file was not quarantined");
        }
        Path quarantine = root.resolve(LearnedAliasStoreV2.QUARANTINE_FILE_NAME);
        byte[] originalQuarantine = Files.readAllBytes(quarantine);
        String tool = com.player2.playerengine.retrieval.CanonicalCommandContracts.retrievableIds().iterator().next();
        LearnedAliasStoreV2.Data data = new LearnedAliasStoreV2.Data(owner, 7, List.of(
                new LearnedAliasStoreV2.Partition("en_us", tool, List.of("collect"), List.of()),
                new LearnedAliasStoreV2.Partition("fr_fr", tool, List.of("ramasse"), List.of()),
                new LearnedAliasStoreV2.Partition("de_de", tool, List.of("sammle"), List.of())));
        LearnedAliasStoreV2.writeAtomic(root, data);
        String lateLegacy = "{\"schemaVersion\":1,\"late\":true}";
        Files.writeString(legacy, lateLegacy);
        LearnedAliasStoreV2.ReadResult loaded = LearnedAliasStoreV2.load(root, owner);
        if (!loaded.available() || loaded.data().partitions().size() != 3
                || !Files.exists(legacy)
                || !lateLegacy.equals(Files.readString(legacy))
                || !java.util.Arrays.equals(originalQuarantine, Files.readAllBytes(quarantine))) {
            throw new AssertionError("coexisting legacy data was loaded or overwrote prior quarantine evidence");
        }
        if (LearnedAliasStoreV2.reset(loaded.data(), tool) != 3
                || LearnedAliasStoreV2.resetData(loaded.data(), tool).partitions().size() != 0) {
            throw new AssertionError("all-locale reset failed");
        }
        deleteTree(root);
    }

    public static void fallbackNeverLearnsAsEnglish() throws Exception {
        UUID owner = UUID.randomUUID();
        RetrievalTurnSnapshot ordinaryEnglish = RetrievalTurnSnapshot.available(
                owner, "en_us", "en_us", com.player2.playerengine.retrieval.RetrievalPromptCacheKey.EMPTY_HASH,
                CanonicalCommandContracts.canonicalCommandSetHash(), 10, false);
        if (!ordinaryEnglish.learningAllowed()
                || !AliasLearningService.permitsLocalizedLearning(owner, ordinaryEnglish)) {
            throw new AssertionError("ordinary English learning was not preserved");
        }
        RetrievalTurnSnapshot fallback = RetrievalTurnSnapshot.withEnglishFallback(
                owner, "fr_fr", RetrievalFailureReason.PACK_UNAVAILABLE.code(),
                CanonicalCommandContracts.canonicalCommandSetHash(), 11, false);
        if (!"fr_fr".equals(fallback.resolvedPreferenceLocale())
                || !"en_us".equals(fallback.activeRetrievalLocale())
                || !RetrievalFailureReason.PACK_UNAVAILABLE.code().equals(fallback.packStatusReason())
                || fallback.learningAllowed()
                || AliasLearningService.permitsLocalizedLearning(owner, fallback)) {
            throw new AssertionError("fallback snapshot crossed the learned-alias fence");
        }
        Path root = Files.createTempDirectory("playerengine-fallback-learning-");
        if (Files.exists(root.resolve(LearnedAliasStoreV2.FILE_NAME))) {
            throw new AssertionError("fallback learning unexpectedly wrote a v2 row");
        }
        deleteTree(root);
    }

    public static void invalidPartitionSetsFailClosed() {
        UUID owner = UUID.randomUUID();
        String tool = CanonicalCommandContracts.retrievableIds().iterator().next();
        LearnedAliasStoreV2.Partition row = new LearnedAliasStoreV2.Partition(
                "fr_fr", tool, List.of("ramasse"), List.of());
        assertInvalid(() -> new LearnedAliasStoreV2.Data(owner, 1, List.of(row, row)),
                "duplicate learned partition accepted");
        assertInvalid(() -> new LearnedAliasStoreV2.Data(owner, 1, List.of(
                        new LearnedAliasStoreV2.Partition("fr_fr", tool,
                                java.util.Collections.nCopies(
                                        LearnedAliasStoreV2.MAX_KEYWORDS_PER_PARTITION + 1, "ramasse"),
                                List.of()))),
                "learned keyword cap bypassed");
        assertInvalid(() -> new LearnedAliasStoreV2.Data(owner, 1, List.of(
                        new LearnedAliasStoreV2.Partition("fr_fr", tool, List.of(),
                                java.util.Collections.nCopies(
                                        LearnedAliasStoreV2.MAX_EXAMPLES_PER_PARTITION + 1, "ramasse ceci")))),
                "learned example cap bypassed");
    }

    private static void assertInvalid(Runnable action, String message) {
        try {
            action.run();
            throw new AssertionError(message);
        } catch (IllegalArgumentException expected) {
            // Expected fail-closed boundary.
        }
    }

    private static void deleteTree(Path root) throws Exception {
        try (var paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (Exception ignored) { }
            });
        }
    }
}
