package com.player2.playerengine.retrieval.locale;

import com.player2.playerengine.agentic.AgenticRetrievalLifecycleSelfTest;
import com.player2.playerengine.commands.AgenticCommandRetrievalStatusSelfTest;
import com.player2.playerengine.player2api.network.CommandLocaleHintSelfTest;
import com.player2.playerengine.retrieval.learning.AliasLearningServiceSelfTest;
import com.player2.playerengine.retrieval.learning.LearnedAliasIndexCacheSelfTest;
import com.player2.playerengine.retrieval.RetrievalPromptCacheSelfTest;
import com.player2.playerengine.retrieval.RetrievalTurnCoordinatorSelfTest;
import com.player2.playerengine.retrieval.RetrievalFailureReason;
import com.player2.playerengine.retrieval.ComposedToolRetriever;
import com.player2.playerengine.retrieval.ComposedToolRetrieverSelfTest;
import com.player2.playerengine.retrieval.RetrievalConfidenceThresholds;
import com.player2.playerengine.retrieval.RetrievalResult;
import com.player2.playerengine.retrieval.SeedToolMetadata;
import com.player2.playerengine.retrieval.ToolMetadataRegistry;
import com.player2.playerengine.retrieval.ToolRetriever;

import java.io.InputStream;

/** Named environment-free harness used by the strict startup/build JavaExec gate. */
public final class CommandLocaleSelfTestSuite {
    private CommandLocaleSelfTestSuite() {}

    public static void main(String[] args) { runAll(); }

    public static void runAll() {
        RetrievalLocaleCoverageSelfTest.runAll();
        ProductionLocaleCatalogLoaderSelfTest.runAll();
        CommandLocalePolicySelfTest.runAll();
        LocalizedToolRetrieverSelfTest.runAll();
        ComposedToolRetrieverSelfTest.runAll();
        AliasLearningServiceSelfTest.runAll();
        LearnedAliasIndexCacheSelfTest.runAll();
        CommandLocaleHintSelfTest.runAll();
        RetrievalPromptCacheSelfTest.runAll();
        RetrievalTurnCoordinatorSelfTest.runAll();
        AgenticRetrievalLifecycleSelfTest.runAll();
        AgenticCommandRetrievalStatusSelfTest.runAll();
        boundedFailureEgress();
    }

    /** Failure/status surfaces contain only closed reason identities, never raw input or exceptions. */
    public static void boundedFailureEgress() {
        for (RetrievalFailureReason reason : RetrievalFailureReason.values()) {
            if (!RetrievalFailureReason.isCode(reason.code()) || reason.code().length() > 64) {
                throw new AssertionError("unbounded failure reason");
            }
        }

        String sentinel = "RAW_LOG_OR_STACK_SENTINEL";
        ClassLoader throwing = new ClassLoader(CommandLocaleSelfTestSuite.class.getClassLoader()) {
            @Override
            public InputStream getResourceAsStream(String name) {
                if (ProductionLocaleCatalogLoader.MANIFEST_PATH.equals(name)) {
                    throw new IllegalStateException(sentinel + "\nsynthetic stack payload");
                }
                return super.getResourceAsStream(name);
            }
        };
        ProductionLocaleCatalogLoader.LoadResult load = ProductionLocaleCatalogLoader.load(throwing);
        if (!RetrievalFailureReason.GLOBAL_MANIFEST_INVALID.code().equals(load.globalReason())
                || load.globalReason().contains(sentinel)
                || load.statuses().values().stream().anyMatch(status ->
                        status.reason().contains(sentinel))) {
            throw new AssertionError("thrown loader content reached bounded diagnostics");
        }

        ToolRetriever canonical = ToolRetriever.buildInMemory(
                ToolMetadataRegistry.create(SeedToolMetadata.retrievable()));
        RetrievalResult oversized = new ComposedToolRetriever(canonical, null, null, null)
                .retrieveWithConfidence(sentinel + "x".repeat(600), 5, null,
                        RetrievalConfidenceThresholds.defaults());
        if (!oversized.hits().isEmpty()
                || !RetrievalFailureReason.PACK_SCHEMA_INVALID.code().equals(
                        oversized.confidence().reason())
                || oversized.confidence().reason().contains(sentinel)) {
            throw new AssertionError("oversized raw input reached retrieval diagnostics");
        }
    }
}
