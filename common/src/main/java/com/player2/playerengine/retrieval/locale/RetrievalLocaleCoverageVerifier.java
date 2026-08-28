package com.player2.playerengine.retrieval.locale;

import com.player2.playerengine.retrieval.CanonicalCommandContracts;
import com.player2.playerengine.retrieval.ProductionRetrievalRegistry;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.commands.base.CommandExecutor;

import java.util.LinkedHashSet;
import java.util.Set;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Strict startup gate for canonical/seed/pack identity coverage. */
public final class RetrievalLocaleCoverageVerifier {
    private static final Logger LOGGER = LogManager.getLogger(RetrievalLocaleCoverageVerifier.class);
    private RetrievalLocaleCoverageVerifier() {}

    public static Verification verifyAfterRegistration() {
        return enforce(CanonicalCommandContracts.expectedLiveIds());
    }

    public static Verification verifyAfterRegistration(CommandExecutor executor) {
        if (executor == null) return enforce(Set.of());
        LinkedHashSet<String> registered = new LinkedHashSet<>();
        executor.allCommands().forEach(command -> registered.add(command.getName()));
        return enforce(Set.copyOf(registered));
    }

    private static Verification enforce(Set<String> registered) {
        Verification result = verify(registered, ProductionRetrievalRegistry.localeCatalog());
        if (!result.success()) {
            LinkedHashSet<String> missing = new LinkedHashSet<>(CanonicalCommandContracts.expectedLiveIds());
            missing.removeAll(registered);
            LinkedHashSet<String> extra = new LinkedHashSet<>(registered);
            extra.removeAll(CanonicalCommandContracts.expectedLiveIds());
            if (Boolean.getBoolean("playerengine.commandLocale.strict")) {
                throw new IllegalStateException("command locale coverage failed: " + result.reason()
                        + " missing=" + missing + " extra=" + extra);
            }
            LOGGER.warn("Command locale coverage unavailable code={} canonical={} packs={} statuses={}",
                    result.reason(), result.canonicalCount(), result.availablePackCount(), result.statusCount());
        } else {
            LOGGER.info("Command locale coverage ready canonical={} packs={} hash={}",
                    result.canonicalCount(), result.availablePackCount(),
                    CanonicalCommandContracts.canonicalCommandSetHash());
        }
        return result;
    }

    public static Verification verify(Set<String> registeredIds,
                                      ProductionLocaleCatalogLoader.LoadResult loaded) {
        Set<String> expectedRetrievable = CanonicalCommandContracts.retrievableIds();
        Set<String> expectedLive = CanonicalCommandContracts.expectedLiveIds();
        if (registeredIds == null || !registeredIds.equals(expectedLive)) {
            return new Verification(false, RetrievalFailureReason.GLOBAL_COMMAND_SET_MISMATCH.code(),
                    expectedRetrievable.size(), 0, 0);
        }
        int available = loaded == null ? 0 : loaded.indexes().size();
        int statuses = loaded == null ? 0 : loaded.statuses().size();
        if (loaded == null || statuses != SupportedCommandLocales.nonEnglish().size()) {
            return new Verification(false, "GLOBAL_MANIFEST_INVALID", expectedRetrievable.size(), available, statuses);
        }
        if (!loaded.indexes().keySet().equals(SupportedCommandLocales.nonEnglish())) {
            return new Verification(false, "PACK_UNAVAILABLE", expectedRetrievable.size(), available, statuses);
        }
        for (LocalizedAliasIndex index : loaded.indexes().values()) {
            if (index == null || !index.commands().keySet().equals(expectedRetrievable)) {
                return new Verification(false, RetrievalFailureReason.GLOBAL_COMMAND_SET_MISMATCH.code(),
                        expectedRetrievable.size(), available, statuses);
            }
        }
        if (available != SupportedCommandLocales.nonEnglish().size()) {
            // Production can degrade one locale to English; strict startup requires the release pack set.
            return new Verification(false, "PACK_UNAVAILABLE", expectedRetrievable.size(), available, statuses);
        }
        return new Verification(true, "AVAILABLE", expectedRetrievable.size(), available, statuses);
    }

    public record Verification(boolean success, String reason, int canonicalCount,
                               int availablePackCount, int statusCount) {}
}
