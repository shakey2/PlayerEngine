package com.player2.playerengine.retrieval;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.player2.playerengine.PlayerEnginePaths;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Set;
import java.util.List;
import java.util.UUID;

/** Write-only local diagnostics. No log contents, prompts, responses or API payloads enter this sink. */
public final class RetrievalTraceLogger {
    private static final Logger LOGGER = LogManager.getLogger(RetrievalTraceLogger.class);
    static final int MAX_FILE_BYTES = 5 * 1024 * 1024;
    static final int BACKUPS = 3;
    static final int MAX_QUERY_CHARS = 32_768;
    private static boolean warnedFailure;

    private RetrievalTraceLogger() {}

    /** Observe every real lookup, including rephrase retries, without retaining or reading logs. */
    public static ToolRetrievalService trace(ToolRetrievalService delegate, UUID bot, UUID owner, long turn) {
        if (delegate == null) return null;
        return new ToolRetrievalService() {
            private int lookups;
            @Override public ToolMetadataRegistry getRegistry() { return delegate.getRegistry(); }
            @Override public RetrievalTurnSnapshot effectiveSnapshot() { return delegate.effectiveSnapshot(); }
            @Override public List<RetrievalHit> retrieve(String query, int topK) {
                return retrieve(query, topK, (Set<String>) null);
            }
            @Override public List<RetrievalHit> retrieve(String query, int topK, Set<String> filter) {
                return retrieveWithConfidence(query, topK, filter, RetrievalConfidenceThresholds.defaults()).hits();
            }
            @Override public RetrievalResult retrieveWithConfidence(String query, int topK, Set<String> filter,
                    RetrievalConfidenceThresholds thresholds) {
                return retrieveWithConfidence(query, topK, filter, thresholds, null);
            }
            @Override public RetrievalResult retrieveWithConfidence(String query, int topK, Set<String> filter,
                    RetrievalConfidenceThresholds thresholds, RetrievalTurnSnapshot snapshot) {
                RetrievalResult result;
                String decision = ++lookups == 1 ? "first_lookup" : "retry_lookup";
                try {
                    result = delegate.retrieveWithConfidence(query, topK, filter, thresholds, snapshot);
                    if (result == null || result.hits() == null || result.confidence() == null) {
                        throw new IllegalStateException("missing retrieval result");
                    }
                } catch (RuntimeException failedLookup) {
                    decision = "lookup_failed";
                    result = new RetrievalResult(List.of(), new RetrievalConfidence(0, 0, 0, 0,
                            true, true, "retrieval_failed"));
                }
                RetrievalTurnSnapshot effective = snapshot;
                try {
                    if (delegate.effectiveSnapshot() != null) effective = delegate.effectiveSnapshot();
                } catch (RuntimeException unavailableSnapshot) {
                    // Diagnostics must not turn an already safe fallback result into an exception.
                }
                record(bot, owner, turn, query, topK, effective == null ? snapshot : effective,
                        decision, result, "unselected", Set.of());
                return result;
            }
        };
    }

    public static void record(UUID bot, UUID owner, long turn, String query, int topK,
                              RetrievalTurnSnapshot snapshot, String decision, RetrievalResult result,
                              String promptMode, Set<String> exposedIds) {
        try {
            JsonObject row = row(bot, owner, turn, query, topK, snapshot, decision, result, promptMode, exposedIds);
            Path file = PlayerEnginePaths.root().resolve("logs/retrieval/retrieval.jsonl");
            if (!append(file, row, MAX_FILE_BYTES)) warnFailureOnce();
        } catch (RuntimeException unavailablePathOrRecord) {
            warnFailureOnce();
        }
    }

    static JsonObject row(UUID bot, UUID owner, long turn, String query, int topK,
                          RetrievalTurnSnapshot snapshot, String decision, RetrievalResult result,
                          String promptMode, Set<String> exposedIds) {
        JsonObject row = new JsonObject();
        row.addProperty("timestamp", Instant.now().toString());
        row.addProperty("botUuid", bot == null ? null : bot.toString());
        row.addProperty("ownerUuid", owner == null ? null : owner.toString());
        row.addProperty("turn", turn);
        row.addProperty("query", boundedQuery(query));
        row.addProperty("queryOriginalChars", query == null ? 0 : query.length());
        row.addProperty("queryTruncated", query != null && query.length() > MAX_QUERY_CHARS);
        row.addProperty("queryLimitChars", MAX_QUERY_CHARS);
        row.addProperty("selectedLocale", snapshot == null ? null : snapshot.resolvedPreferenceLocale());
        row.addProperty("effectiveLocale", snapshot == null ? null : snapshot.activeRetrievalLocale());
        row.addProperty("localeStatus", snapshot == null ? null : snapshot.packStatusReason());
        row.addProperty("topK", topK);
        row.addProperty("decision", decision);
        row.addProperty("promptMode", promptMode);
        JsonArray hits = new JsonArray();
        if (result != null && result.hits() != null) {
            for (RetrievalHit hit : result.hits()) {
                JsonObject item = new JsonObject();
                item.addProperty("toolId", hit.toolId());
                item.addProperty("rank", hits.size() + 1);
                item.add("score", Double.isFinite(hit.score())
                        ? new com.google.gson.JsonPrimitive(hit.score()) : JsonNull.INSTANCE);
                JsonArray ranks = new JsonArray();
                for (int rank : hit.retrieverRanks()) {
                    if (rank == Integer.MAX_VALUE) ranks.add(JsonNull.INSTANCE);
                    else ranks.add(rank);
                }
                item.add("retrieverRanks", ranks);
                item.addProperty("evidence", hit.evidenceKind().name());
                item.addProperty("exactAuthority", hit.exactAuthority());
                hits.add(item);
            }
        }
        row.add("hits", hits);
        RetrievalConfidence confidence = result == null ? null : result.confidence();
        row.addProperty("confidenceReason", confidence == null ? null : confidence.reason());
        row.addProperty("weak", confidence == null ? null : confidence.weak());
        row.addProperty("coverage", confidence == null ? null : confidence.queryTokenCoverage());
        JsonArray exposed = new JsonArray();
        if (exposedIds != null) exposedIds.stream().sorted().forEach(exposed::add);
        row.add("exposedIds", exposed);
        return row;
    }

    private static String boundedQuery(String query) {
        if (query == null || query.length() <= MAX_QUERY_CHARS) return query;
        int end = MAX_QUERY_CHARS;
        if (Character.isHighSurrogate(query.charAt(end - 1))) end--;
        return query.substring(0, end);
    }

    // ponytail: one instance-wide lock; retrieval records are small and written only at turn boundaries.
    static synchronized boolean append(Path file, JsonObject row, int maxBytes) {
        try {
            byte[] bytes = (row.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > maxBytes) return false;
            Files.createDirectories(file.getParent());
            if (Files.exists(file) && Files.size(file) + bytes.length > maxBytes) {
                for (int i = BACKUPS - 1; i >= 1; i--) {
                    Path prior = file.resolveSibling(file.getFileName() + "." + i);
                    if (Files.exists(prior)) Files.move(prior,
                            file.resolveSibling(file.getFileName() + "." + (i + 1)),
                            StandardCopyOption.REPLACE_EXISTING);
                }
                Files.move(file, file.resolveSibling(file.getFileName() + ".1"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            Files.write(file, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return true;
        } catch (IOException | RuntimeException unavailableDisk) {
            return false;
        }
    }

    private static synchronized void warnFailureOnce() {
        if (warnedFailure) return;
        warnedFailure = true;
        LOGGER.warn("Retrieval diagnostics could not be written; command retrieval continues normally.");
    }
}
